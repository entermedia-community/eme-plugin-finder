package org.entermediadb.email;

import java.io.File;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.mail.internet.InternetAddress;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.mediadb.BaseJsonModule;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.WebPageRequest;
import org.openedit.hittracker.HitTracker;
import org.openedit.users.User;
import org.openedit.util.ExecutorManager;

/**
 * services/mailbox: the signed-in user's own mail account, limited to mail from emecontact records.
 *
 * Mail is on the server in the catalog settings mailbox_server, mailbox_imap_port and mailbox_smtp_port,
 * unless the address belongs to a known provider or the user gave other servers. See MailboxServers.
 */
public class MailboxModule extends BaseJsonModule
{
	private static final Log log = LogFactory.getLog(MailboxModule.class);

	private static final int MAX_RECENT = 50;
	private static final int MAX_TEXT = 200000;
	private static final int MAX_SUBJECT = 500;
	private static final int MAX_CC = 50;
	/** Many mail servers refuse a message over 25 MB, and encoding makes files a third larger */
	private static final long MAX_ATTACHMENTS = 15L * 1024 * 1024;

	/** How often mail is copied to the database while someone has the mailbox open */
	private static final long STORE_EVERY = 5 * 60 * 1000;

	/** When the mail of a user was last copied */
	private static final Map<String, Long> STORED = new ConcurrentHashMap<>();

	private interface Action
	{
		void run(MediaArchive inArchive, MailboxAccountStore inStore, String inUserId, JSONObject inResult) throws Exception;
	}

	/**
	 * Which address is connected, if any, and its settings in the form that connectAccount takes them.
	 * Never the password. The servers are left out when the administrator set them.
	 */
	public void loadAccount(WebPageRequest inReq)
	{
		answer(inReq, false, (archive, store, userid, result) ->
		{
			MailboxAccountStore.Account account = store.load(userid);
			putAccount(result, account);
			if (account == null)
			{
				return;
			}
			result.put("username", account.username().equals(account.email()) ? "" : account.username());
			MailboxServers servers = account.servers();
			if (servers != null)
			{
				result.put("imapserver", servers.imap().host());
				result.put("imapsecurity", servers.imap().starttls() ? "starttls" : "ssl");
				result.put("smtpserver", servers.smtp().host());
				result.put("smtpsecurity", servers.smtp().starttls() ? "starttls" : "ssl");
			}
		});
	}

	/**
	 * Connects an address after its mail servers accepted the login: email and password, and for another
	 * mail server also imapserver, smtpserver, imapsecurity and smtpsecurity (ssl or starttls), and
	 * optionally username. To change the connected account, password can be empty to keep the saved one.
	 */
	public void connectAccount(WebPageRequest inReq)
	{
		answer(inReq, true, (archive, store, userid, result) ->
		{
			String email = string(inReq, "email").trim();
			String password = string(inReq, "password");
			MailboxAccountStore.Account saved = password.isEmpty() ? store.load(userid) : null;
			if (!email.matches("[^@\\s]+@[^@\\s]+") || (password.isEmpty() && saved == null))
			{
				throw new MailboxException("Enter your email address and password");
			}
			String imap = string(inReq, "imapserver").trim();
			String smtp = string(inReq, "smtpserver").trim();
			MailboxServers servers = imap.isEmpty() && smtp.isEmpty() ? MailboxServers.known(email)
				: MailboxServers.custom(imap, "starttls".equals(string(inReq, "imapsecurity")), smtp, "starttls".equals(string(inReq, "smtpsecurity")));
			if (saved != null)
			{
				// Else someone using this session could send the saved password to a server of their own
				if (!saved.email().equalsIgnoreCase(email) || !MailboxServers.sameHosts(saved.servers(), servers))
				{
					throw new MailboxException("Enter the password again to change the email address or a mail server");
				}
				password = saved.password();
			}
			String username = string(inReq, "username").trim();
			MailboxAccountStore.Account account = new MailboxAccountStore.Account(email, username.isEmpty() ? email : username, password, servers);
			client(archive, account).verify();
			store.save(userid, account);
			STORED.remove(archive.getCatalogId() + "/" + userid);
			putAccount(result, account);
		});
	}

	public void disconnectAccount(WebPageRequest inReq)
	{
		answer(inReq, true, (archive, store, userid, result) ->
		{
			store.delete(userid);
			putAccount(result, null);
		});
	}

	/** The contacts with recent or unread mail and how much is unread, and the recent mail of all contacts */
	public void loadInbox(WebPageRequest inReq)
	{
		answer(inReq, false, (archive, store, userid, result) ->
		{
			MailboxAccountStore.Account account = store.load(userid);
			putAccount(result, account);
			JSONArray recent = new JSONArray();
			Map<String, JSONObject> senders = new LinkedHashMap<>(); // the contact with the newest mail first
			if (account != null)
			{
				Map<String, Data> contacts = contactsByAddress(archive);
				for (Object row : client(archive, account).inbox(contacts.keySet()))
				{
					JSONObject message = (JSONObject) row;
					Data contact = contacts.get(message.remove("contactaddress"));
					message.put("contact", contactJson(contact));
					JSONObject sender = senders.computeIfAbsent(contact.getId(), id -> contactJson(contact));
					sender.merge("unread", Boolean.TRUE.equals(message.get("unread")) ? 1 : 0, (a, b) -> (Integer) a + (Integer) b);
					if (recent.size() < MAX_RECENT)
					{
						recent.add(message);
					}
				}
				storeMail(archive, account, inReq.getUser(), contacts); // the login just worked, so this cannot get the user blocked
			}
			JSONArray contacts = new JSONArray();
			contacts.addAll(senders.values());
			result.put("contacts", contacts);
			result.put("messages", recent);
		});
	}

	/** The mail from and to one contact: contactid */
	public void loadConversation(WebPageRequest inReq)
	{
		answer(inReq, false, (archive, store, userid, result) ->
		{
			String id = inReq.getRequestParameter("contactid");
			Data contact = id == null ? null : (Data) archive.getSearcher("emecontact").searchById(id);
			if (contact == null)
			{
				throw new MailboxException("This contact does not exist");
			}
			result.put("contact", contactJson(contact));
			result.put("messages", connected(archive, store, userid).conversation(addresses(contact)));
		});
	}

	/** One message with its body: id. Marks it as read. */
	public void loadMessage(WebPageRequest inReq)
	{
		answer(inReq, false, (archive, store, userid, result) ->
			result.put("message", connected(archive, store, userid).message(inReq.getRequestParameter("id"))));
	}

	/** One attachment: id of the message, and index */
	public void loadAttachment(WebPageRequest inReq)
	{
		answer(inReq, false, (archive, store, userid, result) ->
		{
			String index = inReq.getRequestParameter("index");
			int number = index != null && index.matches("\\d{1,4}") ? Integer.parseInt(index) : -1;
			result.put("attachment", connected(archive, store, userid).attachment(inReq.getRequestParameter("id"), number));
		});
	}

	/** Answers a message: id and text */
	public void sendReply(WebPageRequest inReq)
	{
		answer(inReq, true, (archive, store, userid, result) ->
		{
			MailboxClient.Sent sent = connected(archive, store, userid).reply(string(inReq, "id"), text(inReq), senderName(inReq));
			storeSent(archive, store, inReq.getUser(), sent, null);
			result.put("savedtosent", sent.saved());
		});
	}

	/**
	 * Sends a new message: to, subject and text, and optionally cc (a list of addresses) and attachments
	 * (a list of name and base64 content). Every address must be the one of a contact.
	 */
	public void sendMail(WebPageRequest inReq)
	{
		answer(inReq, true, (archive, store, userid, result) ->
		{
			Map<String, Data> contacts = contactsByAddress(archive);
			String email = string(inReq, "to").trim().toLowerCase();
			InternetAddress to = contactAddress(contacts, email);
			Map<String, InternetAddress> cc = new LinkedHashMap<>();
			for (Object value : list(inReq, "cc"))
			{
				String copy = String.valueOf(value).trim().toLowerCase();
				if (!copy.equals(email))
				{
					cc.put(copy, contactAddress(contacts, copy));
				}
			}
			if (cc.size() > MAX_CC)
			{
				throw new MailboxException("Choose at most " + MAX_CC + " contacts for Cc");
			}
			String subject = string(inReq, "subject").replaceAll("\\s+", " ").trim();
			if (subject.length() > MAX_SUBJECT)
			{
				throw new MailboxException("This subject is too long");
			}
			MailboxClient.Sent sent = connected(archive, store, userid).send(to, cc.values(), subject, text(inReq), attachments(inReq), senderName(inReq));
			storeSent(archive, store, inReq.getUser(), sent, contacts);
			result.put("savedtosent", sent.saved());
		});
	}

	// ---------------------------------------------------------------------

	/** Copies new mail from and to contacts to the emailmessage table, in the background */
	private void storeMail(MediaArchive inArchive, MailboxAccountStore.Account inAccount, User inUser, Map<String, Data> inContacts)
	{
		String key = inArchive.getCatalogId() + "/" + inUser.getId();
		long now = System.currentTimeMillis();
		// One at a time: the time is far ahead while it runs
		boolean[] start = new boolean[1];
		STORED.compute(key, (k, last) ->
		{
			start[0] = last == null || now - last >= STORE_EVERY;
			return start[0] ? Long.valueOf(Long.MAX_VALUE) : last;
		});
		if (!start[0])
		{
			return;
		}
		try
		{
			ExecutorManager executor = (ExecutorManager) getModuleManager().getBean(inArchive.getCatalogId(), "executorManager");
			executor.execute(() ->
			{
				try
				{
					client(inArchive, inAccount).sync(inContacts.keySet(), new MailArchive(inArchive, inUser, inAccount.email(), inContacts));
				}
				catch (Throwable ex)
				{
					log.error("Mail of " + inAccount.email() + " could not be stored", ex);
				}
				finally
				{
					STORED.put(key, System.currentTimeMillis());
				}
			});
		}
		catch (RuntimeException ex)
		{
			STORED.put(key, now);
			log.error("Mail of " + inAccount.email() + " could not be stored", ex);
		}
	}

	/** Never fails: the mail is out, and an error would make the user send it again */
	private void storeSent(MediaArchive inArchive, MailboxAccountStore inStore, User inUser, MailboxClient.Sent inSent, Map<String, Data> inContacts)
	{
		if (inSent.mail() == null)
		{
			return;
		}
		try
		{
			Map<String, Data> contacts = inContacts == null ? contactsByAddress(inArchive) : inContacts;
			new MailArchive(inArchive, inUser, inStore.load(inUser.getId()).email(), contacts).store(inSent.mail());
		}
		catch (Exception ex)
		{
			log.error("A sent email could not be stored", ex);
		}
	}

	private InternetAddress contactAddress(Map<String, Data> inContacts, String inEmail) throws MailboxException
	{
		Data contact = inContacts.get(inEmail);
		if (contact == null)
		{
			throw new MailboxException(inEmail.isEmpty() ? "Choose a contact with an email address" : inEmail + " is not the address of a contact");
		}
		return MailboxClient.address(inEmail, contact.getName());
	}

	private Collection<MailboxClient.Attachment> attachments(WebPageRequest inReq) throws MailboxException
	{
		Collection<MailboxClient.Attachment> attachments = new ArrayList<>();
		long size = 0;
		for (Object row : list(inReq, "attachments"))
		{
			if (!(row instanceof Map<?, ?> file) || !(file.get("name") instanceof String name) || !(file.get("content") instanceof String content))
			{
				throw new MailboxException("An attachment could not be read");
			}
			byte[] data;
			try
			{
				data = Base64.getDecoder().decode(content);
			}
			catch (IllegalArgumentException ex)
			{
				throw new MailboxException("An attachment could not be read", ex);
			}
			size += data.length;
			if (size > MAX_ATTACHMENTS)
			{
				throw new MailboxException("The attachments are larger than 15 MB together");
			}
			String clean = name.replaceAll("[\\p{Cntrl}/\\\\]+", "_").trim(); // no paths or extra mail headers
			attachments.add(new MailboxClient.Attachment(clean.isEmpty() ? "attachment" : clean, data));
		}
		return attachments;
	}

	private Collection<?> list(WebPageRequest inReq, String inKey)
	{
		return inReq.getJsonRequest().get(inKey) instanceof Collection<?> values ? values : List.of();
	}

	private String text(WebPageRequest inReq) throws MailboxException
	{
		String text = string(inReq, "text");
		if (text.isBlank())
		{
			throw new MailboxException("Write a message first");
		}
		if (text.length() > MAX_TEXT)
		{
			throw new MailboxException("This message is too long");
		}
		return text;
	}

	/** The user's own name, or null */
	private String senderName(WebPageRequest inReq)
	{
		User user = inReq.getUser();
		String name = ((user.getFirstName() == null ? "" : user.getFirstName()) + " " + (user.getLastName() == null ? "" : user.getLastName())).trim();
		return name.isEmpty() ? null : name;
	}

	private void answer(WebPageRequest inReq, boolean inChanges, Action inAction)
	{
		JSONObject response = new JSONObject();
		JSONObject result = new JSONObject();
		try
		{
			User user = inReq.getUser();
			if (user == null)
			{
				throw new MailboxException("Please sign in again");
			}
			if (inChanges && !isJsonPost(inReq))
			{
				throw new MailboxException("Send this as a JSON POST request");
			}
			MediaArchive archive = getMediaArchive(inReq);
			MailboxAccountStore store = new MailboxAccountStore(new File(getRoot(), "WEB-INF/data/" + archive.getCatalogId() + "/mailbox"),
				new File(getRoot(), "WEB-INF/mailboxkeys/" + archive.getCatalogId()));
			inAction.run(archive, store, user.getId(), result);
			response.put("status", "ok");
		}
		catch (MailboxException ex)
		{
			result.clear();
			response.put("status", "error");
			response.put("message", ex.getMessage());
		}
		catch (Exception ex)
		{
			log.error("Mailbox request failed", ex);
			result.clear();
			response.put("status", "error");
			response.put("message", "The mailbox request failed on the server");
		}
		result.put("response", response);
		inReq.putPageValue("mailboxjson", result.toJSONString());
	}

	/** A form on another website can post to us with the user's cookie, but not as application/json */
	private boolean isJsonPost(WebPageRequest inReq)
	{
		String type = inReq.getRequest().getContentType();
		return "POST".equals(inReq.getMethod()) && type != null && type.startsWith("application/json") && inReq.getJsonRequest() != null;
	}

	private String string(WebPageRequest inReq, String inKey)
	{
		Object value = inReq.getJsonRequest().get(inKey);
		return value == null ? "" : value.toString();
	}

	private void putAccount(JSONObject inResult, MailboxAccountStore.Account inAccount)
	{
		inResult.put("connected", inAccount != null);
		inResult.put("email", inAccount == null ? "" : inAccount.email());
	}

	private MailboxClient connected(MediaArchive inArchive, MailboxAccountStore inStore, String inUserId) throws MailboxException
	{
		MailboxAccountStore.Account account = inStore.load(inUserId);
		if (account == null)
		{
			throw new MailboxException("Connect your mail account first");
		}
		return client(inArchive, account);
	}

	private MailboxClient client(MediaArchive inArchive, MailboxAccountStore.Account inAccount)
	{
		MailboxServers servers = inAccount.servers();
		if (servers == null)
		{
			String host = setting(inArchive, "mailbox_server", "mail.emediadb.net");
			int imap = Integer.parseInt(setting(inArchive, "mailbox_imap_port", "993"));
			int smtp = Integer.parseInt(setting(inArchive, "mailbox_smtp_port", "465"));
			servers = new MailboxServers(new MailboxServers.Server(host, imap, imap == 143), new MailboxServers.Server(host, smtp, smtp == 587), false);
		}
		return new MailboxClient(servers, inAccount);
	}

	private String setting(MediaArchive inArchive, String inId, String inDefault)
	{
		String value = inArchive.getCatalogSettingValue(inId);
		return value == null || value.isBlank() ? inDefault : value.trim();
	}

	private Map<String, Data> contactsByAddress(MediaArchive inArchive)
	{
		Map<String, Data> contacts = new HashMap<>();
		HitTracker hits = inArchive.query("emecontact").all().search();
		hits.enableBulkOperations();
		for (Object hit : hits)
		{
			for (String address : addresses((Data) hit))
			{
				contacts.putIfAbsent(address, (Data) hit);
			}
		}
		return contacts;
	}

	/** The contact's addresses in lower case; the field sometimes holds more than one */
	private Collection<String> addresses(Data inContact)
	{
		Collection<String> addresses = new java.util.LinkedHashSet<>();
		String email = inContact.get("email");
		if (email != null)
		{
			for (String address : email.toLowerCase().split("[,;\\s]+"))
			{
				if (address.contains("@"))
				{
					addresses.add(address);
				}
			}
		}
		return addresses;
	}

	private JSONObject contactJson(Data inContact)
	{
		JSONObject json = new JSONObject();
		json.put("id", inContact.getId());
		json.put("name", inContact.getName() == null ? inContact.get("email") : inContact.getName());
		json.put("email", inContact.get("email"));
		return json;
	}
}
