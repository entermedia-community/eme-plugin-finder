package org.entermediadb.email;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import javax.activation.DataHandler;
import javax.mail.Address;
import javax.mail.AuthenticationFailedException;
import javax.mail.FetchProfile;
import javax.mail.Flags;
import javax.mail.Folder;
import javax.mail.Message;
import javax.mail.Message.RecipientType;
import javax.mail.MessagingException;
import javax.mail.Multipart;
import javax.mail.Part;
import javax.mail.Session;
import javax.mail.Store;
import javax.mail.Transport;
import javax.mail.UIDFolder;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.mail.internet.MimeUtility;
import javax.mail.search.FlagTerm;
import javax.mail.search.FromStringTerm;
import javax.mail.search.OrTerm;
import javax.mail.search.RecipientStringTerm;
import javax.mail.search.SearchTerm;
import javax.mail.util.ByteArrayDataSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.safety.Safelist;

import com.sun.mail.imap.IMAPFolder;

/**
 * One user's mailbox on the mail server: reads over IMAP and sends over SMTP, both encrypted.
 *
 * Every call opens its own connection, so nothing stays open for a user who left. A message id is
 * "in" or "out" (received or sent), the folder's UIDVALIDITY and the message's UID.
 */
public class MailboxClient
{
	private static final Log log = LogFactory.getLog(MailboxClient.class);

	/** How many of the newest messages are searched for mail from contacts, besides all unread mail */
	private static final int RECENT = 300;
	private static final int MAX_UNREAD = 1000;
	private static final int MAX_CONVERSATION = 200;
	private static final int MAX_STORED = 1000000;
	private static final long MAX_ATTACHMENT = 25L * 1024 * 1024;

	private final MailboxServers fieldServers;
	private final MailboxAccountStore.Account fieldAccount;
	private final String fieldEmail;

	public MailboxClient(MailboxServers inServers, MailboxAccountStore.Account inAccount)
	{
		fieldServers = inServers;
		fieldAccount = inAccount;
		fieldEmail = inAccount.email();
	}

	private interface Work<T>
	{
		T run(Store inStore) throws Exception;
	}

	/** Checks that both servers accept the login */
	public void verify() throws MailboxException
	{
		withStore(store -> null);
		try (Transport transport = connectSmtp())
		{
			log.debug("Connected " + fieldEmail);
		}
		catch (Exception ex)
		{
			throw failure("outgoing (SMTP)", ex);
		}
	}

	/** Mail in the inbox from these addresses (lower case), newest first: all unread and the recent read ones */
	public JSONArray inbox(Collection<String> inAddresses) throws MailboxException
	{
		return withStore(store ->
		{
			Folder inbox = open(store.getFolder("INBOX"), Folder.READ_ONLY);
			Map<Integer, Message> found = new TreeMap<>();
			int count = inbox.getMessageCount();
			if (count > 0)
			{
				for (Message message : inbox.getMessages(Math.max(1, count - RECENT + 1), count))
				{
					found.put(message.getMessageNumber(), message);
				}
				Message[] unread = inbox.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false));
				for (int i = Math.max(0, unread.length - MAX_UNREAD); i < unread.length; i++)
				{
					found.put(unread[i].getMessageNumber(), unread[i]);
				}
			}
			List<JSONObject> rows = new ArrayList<>();
			addRows(rows, inbox, found.values(), "in", inAddresses);
			return newestFirst(rows, Integer.MAX_VALUE);
		});
	}

	/** Mail received from and sent to these addresses (lower case), newest first */
	public JSONArray conversation(Collection<String> inAddresses) throws MailboxException
	{
		return withStore(store ->
		{
			List<JSONObject> rows = new ArrayList<>();
			if (!inAddresses.isEmpty())
			{
				Folder inbox = open(store.getFolder("INBOX"), Folder.READ_ONLY);
				SearchTerm from = new OrTerm(inAddresses.stream().map(FromStringTerm::new).toArray(SearchTerm[]::new));
				addRows(rows, inbox, newest(inbox.search(from)), "in", inAddresses);
				Folder sent = findSent(store);
				if (sent != null)
				{
					open(sent, Folder.READ_ONLY);
					SearchTerm to = new OrTerm(inAddresses.stream().flatMap(a -> Stream.of(new RecipientStringTerm(RecipientType.TO, a), new RecipientStringTerm(RecipientType.CC, a))).toArray(SearchTerm[]::new));
					addRows(rows, sent, newest(sent.search(to)), "out", inAddresses);
				}
			}
			return newestFirst(rows, MAX_CONVERSATION);
		});
	}

	/** One message with its body, and marks it as read */
	public JSONObject message(String inId) throws MailboxException
	{
		return withStore(store ->
		{
			MimeMessage message = find(store, inId, Folder.READ_WRITE);
			Content content = new Content();
			content.read(message);
			message.setFlag(Flags.Flag.SEEN, true);

			JSONObject json = summary(message, inId);
			json.put("to", display(message.getRecipients(RecipientType.TO)));
			json.put("cc", display(message.getRecipients(RecipientType.CC)));
			json.put("replyto", display(replyRecipients(message, inId)));
			json.put("text", content.text.toString().trim());
			content.putHtml(json);
			JSONArray attachments = new JSONArray();
			for (int i = 0; i < content.attachments.size(); i++)
			{
				Part part = content.attachments.get(i);
				JSONObject attachment = new JSONObject();
				attachment.put("index", i);
				attachment.put("name", fileName(part, i));
				attachments.add(attachment);
			}
			json.put("attachments", attachments);
			return json;
		});
	}

	/** The file behind one entry of a message's attachments, base64 encoded */
	public JSONObject attachment(String inId, int inIndex) throws MailboxException
	{
		return withStore(store ->
		{
			Content content = new Content();
			content.read(find(store, inId, Folder.READ_ONLY));
			if (inIndex < 0 || inIndex >= content.attachments.size())
			{
				throw new MailboxException("This attachment does not exist");
			}
			Part part = content.attachments.get(inIndex);
			byte[] data;
			try (InputStream in = open(part))
			{
				data = in.readNBytes((int) MAX_ATTACHMENT + 1);
			}
			if (data.length > MAX_ATTACHMENT)
			{
				throw new MailboxException("This attachment is too large to open here (over 25 MB)");
			}
			JSONObject json = new JSONObject();
			json.put("name", fileName(part, inIndex));
			json.put("content", Base64.getEncoder().encodeToString(data));
			return json;
		});
	}

	/**
	 * Answers a message. The recipient always comes from the message itself, never from the caller.
	 */
	public Sent reply(String inId, String inText, String inFromName) throws MailboxException
	{
		return withStore(store ->
		{
			MimeMessage original = find(store, inId, Folder.READ_WRITE);
			Address[] recipients = replyRecipients(original, inId);
			if (recipients == null || recipients.length == 0)
			{
				throw new MailboxException("This message has no address to reply to");
			}
			Content content = new Content();
			content.read(original);

			MimeMessage reply = (MimeMessage) original.reply(false, false);
			reply.setRecipients(RecipientType.TO, recipients);
			reply.setFrom(new InternetAddress(fieldEmail, inFromName, "UTF-8"));
			reply.setSentDate(new Date());
			reply.setText(inText.trim() + "\n\n" + quote(original, content.plain()), "UTF-8");
			reply.saveChanges();
			send(reply);

			// The mail is out. A failure from here on must not look like it was not sent, or it is sent twice.
			try
			{
				original.setFlag(Flags.Flag.SEEN, true);
				original.setFlag(Flags.Flag.ANSWERED, true);
				saveSent(store, reply);
				return new Sent(true, sentMail(reply));
			}
			catch (MessagingException ex)
			{
				log.error("Reply was sent, but not saved in the sent folder of " + fieldEmail, ex);
				return new Sent(false, sentMail(reply));
			}
		});
	}

	/** A file to send */
	public record Attachment(String name, byte[] content)
	{
	}

	/** An address with the name to show, which can be null */
	public static InternetAddress address(String inEmail, String inName) throws MailboxException
	{
		try
		{
			InternetAddress address = new InternetAddress(inEmail, inName, "UTF-8");
			address.validate();
			return address;
		}
		catch (Exception ex)
		{
			throw new MailboxException(inEmail + " is not a valid email address", ex);
		}
	}

	/** Sends a new message */
	public Sent send(InternetAddress inTo, Collection<InternetAddress> inCc, String inSubject, String inText, Collection<Attachment> inAttachments, String inFromName) throws MailboxException
	{
		return withStore(store ->
		{
			MimeMessage message = compose(new InternetAddress(fieldEmail, inFromName, "UTF-8"), inTo, inCc, inSubject, inText, inAttachments);
			send(message);

			// The mail is out, see reply
			try
			{
				saveSent(store, message);
				return new Sent(true, sentMail(message));
			}
			catch (MessagingException ex)
			{
				log.error("Mail was sent, but not saved in the sent folder of " + fieldEmail, ex);
				return new Sent(false, sentMail(message));
			}
		});
	}

	/**
	 * A mail that is out.
	 *
	 * @param saved false when no copy could be put in the sent folder
	 * @param mail null when it could not be read back
	 */
	public record Sent(boolean saved, Mail mail)
	{
	}

	/**
	 * What is stored of an email.
	 *
	 * @param mailboxId null when it was just sent, and its place in the sent folder is not known
	 * @param messageId the Message-ID header, or null
	 * @param addresses in lower case: the sender of received mail, or the recipients of sent mail
	 */
	public record Mail(boolean sent, String mailboxId, String messageId, String subject, String from, String to, String cc, Date date, String text, String html, List<String> attachments, Set<String> addresses)
	{
		/** What tells this mail from the others in the same direction */
		public String key()
		{
			return messageId == null ? mailboxId : messageId;
		}
	}

	/** Where {@link #sync} stores mail */
	public interface Keeper
	{
		/** The UID of the newest mail stored from this folder, or 0 */
		long lastUid(boolean inSent, long inValidity);

		/** Which of these keys are stored already */
		Set<String> stored(boolean inSent, long inValidity, Collection<String> inKeys);

		void store(Mail inMail);
	}

	/**
	 * Stores the mail received from and sent to these addresses (lower case) that is not stored yet: all that
	 * arrived since the last time, and the recent mail before that. Nothing is marked as read.
	 */
	public void sync(Collection<String> inAddresses, Keeper inKeeper) throws MailboxException
	{
		withStore(store ->
		{
			sync(open(store.getFolder("INBOX"), Folder.READ_ONLY), false, inAddresses, inKeeper);
			Folder sent = findSent(store);
			if (sent != null)
			{
				sync(open(sent, Folder.READ_ONLY), true, inAddresses, inKeeper);
			}
			return null;
		});
	}

	void sync(Folder inFolder, boolean inSent, Collection<String> inAddresses, Keeper inKeeper) throws MessagingException
	{
		int count = inFolder.getMessageCount();
		if (count == 0)
		{
			return;
		}
		UIDFolder uids = (UIDFolder) inFolder;
		long validity = uids.getUIDValidity();
		Map<Integer, Message> found = new TreeMap<>(); // the oldest first, so that a sync that stops halfway can go on
		for (Message message : inFolder.getMessages(Math.max(1, count - RECENT + 1), count))
		{
			found.put(message.getMessageNumber(), message);
		}
		long last = inKeeper.lastUid(inSent, validity);
		if (last > 0)
		{
			for (Message message : uids.getMessagesByUID(last + 1, UIDFolder.LASTUID))
			{
				found.put(message.getMessageNumber(), message);
			}
		}
		fetch(inFolder, found.values());

		Map<String, Message> wanted = new java.util.LinkedHashMap<>();
		for (Message message : found.values())
		{
			if (!message.isSet(Flags.Flag.DELETED) && addresses(message, inSent).stream().anyMatch(inAddresses::contains))
			{
				String id = ((MimeMessage) message).getMessageID();
				wanted.putIfAbsent(id == null ? prefix(inSent, validity) + uids.getUID(message) : id, message);
			}
		}
		wanted.keySet().removeAll(inKeeper.stored(inSent, validity, wanted.keySet()));
		for (Message message : wanted.values())
		{
			try
			{
				inKeeper.store(mail((MimeMessage) message, inSent, prefix(inSent, validity) + uids.getUID(message)));
			}
			catch (Exception ex)
			{
				if (!inFolder.isOpen())
				{
					throw new MessagingException("The connection was lost", ex);
				}
				log.error("An email of " + fieldEmail + " could not be stored", ex);
			}
		}
	}

	/** Never fails: the mail is out, and an error would make the user send it again */
	private Mail sentMail(MimeMessage inMessage)
	{
		try
		{
			return mail(inMessage, true, null);
		}
		catch (Exception ex)
		{
			log.error("Mail sent from " + fieldEmail + " could not be read back", ex);
			return null;
		}
	}

	Mail mail(MimeMessage inMessage, boolean inSent, String inMailboxId) throws Exception
	{
		Content content = new Content();
		content.read(inMessage);
		JSONObject html = new JSONObject();
		content.putHtml(html);
		List<String> files = new ArrayList<>();
		for (Part part : content.attachments)
		{
			files.add(fileName(part, files.size()));
		}
		Date date = inMessage.getReceivedDate() == null ? inMessage.getSentDate() : inMessage.getReceivedDate();
		return new Mail(inSent, inMailboxId, inMessage.getMessageID(), inMessage.getSubject() == null ? "" : inMessage.getSubject(),
			display(inMessage.getFrom()), display(inMessage.getRecipients(RecipientType.TO)), display(inMessage.getRecipients(RecipientType.CC)),
			date, cut(content.plain().trim()), cut((String) html.get("html")), files, addresses(inMessage, inSent));
	}

	private String cut(String inText)
	{
		return inText.length() > MAX_STORED ? inText.substring(0, MAX_STORED) : inText;
	}

	private Set<String> addresses(Message inMessage, boolean inSent) throws MessagingException
	{
		Set<String> all = new LinkedHashSet<>();
		for (Address[] some : inSent ? new Address[][] { inMessage.getRecipients(RecipientType.TO), inMessage.getRecipients(RecipientType.CC) } : new Address[][] { inMessage.getFrom() })
		{
			for (Address address : some == null ? new Address[0] : some)
			{
				if (address instanceof InternetAddress internet && internet.getAddress() != null)
				{
					all.add(internet.getAddress().toLowerCase());
				}
			}
		}
		return all;
	}

	/** How the ids of the messages in a folder start */
	static String prefix(boolean inSent, long inValidity)
	{
		return (inSent ? "out." : "in.") + inValidity + ".";
	}

	static MimeMessage compose(InternetAddress inFrom, InternetAddress inTo, Collection<InternetAddress> inCc, String inSubject, String inText, Collection<Attachment> inAttachments) throws Exception
	{
		MimeMessage message = new MimeMessage((Session) null);
		message.setFrom(inFrom);
		message.setRecipient(RecipientType.TO, inTo);
		message.setRecipients(RecipientType.CC, inCc.toArray(new Address[0]));
		message.setSubject(inSubject, "UTF-8");
		message.setSentDate(new Date());
		if (inAttachments.isEmpty())
		{
			message.setText(inText.trim(), "UTF-8");
		}
		else
		{
			MimeBodyPart text = new MimeBodyPart();
			text.setText(inText.trim(), "UTF-8");
			MimeMultipart parts = new MimeMultipart(text);
			for (Attachment attachment : inAttachments)
			{
				String type = URLConnection.guessContentTypeFromName(attachment.name());
				MimeBodyPart part = new MimeBodyPart();
				part.setDataHandler(new DataHandler(new ByteArrayDataSource(attachment.content(), type == null ? "application/octet-stream" : type)));
				part.setFileName(MimeUtility.encodeText(attachment.name(), "UTF-8", null));
				part.setDisposition(Part.ATTACHMENT);
				parts.addBodyPart(part);
			}
			message.setContent(parts);
		}
		message.saveChanges();
		return message;
	}

	private void saveSent(Store inStore, MimeMessage inMessage) throws MessagingException
	{
		if (fieldServers.savesSentMail())
		{
			return;
		}
		Folder sent = findSent(inStore);
		if (sent == null)
		{
			sent = inStore.getFolder("Sent");
			sent.create(Folder.HOLDS_MESSAGES);
		}
		inMessage.setFlag(Flags.Flag.SEEN, true);
		sent.appendMessages(new Message[] { inMessage });
	}

	// ---------------------------------------------------------------------
	// Connections
	// ---------------------------------------------------------------------

	private <T> T withStore(Work<T> inWork) throws MailboxException
	{
		Store store = null;
		try
		{
			MailboxServers.Server imap = fieldServers.imap();
			String protocol = imap.starttls() ? "imap" : "imaps";
			store = Session.getInstance(properties(protocol, imap)).getStore(protocol);
			store.connect(imap.host(), imap.port(), fieldAccount.username(), fieldAccount.password());
			return inWork.run(store);
		}
		catch (MailboxException ex)
		{
			throw ex;
		}
		catch (Exception ex)
		{
			throw failure("incoming (IMAP)", ex);
		}
		finally
		{
			if (store != null)
			{
				try
				{
					store.close(); // also closes its folders, without expunging
				}
				catch (MessagingException ex)
				{
					log.debug("Could not close the mailbox", ex);
				}
			}
		}
	}

	private void send(MimeMessage inMessage) throws MailboxException
	{
		try (Transport transport = connectSmtp())
		{
			transport.sendMessage(inMessage, inMessage.getAllRecipients());
		}
		catch (MessagingException ex)
		{
			log.error("Could not send mail from " + fieldEmail, ex);
			throw new MailboxException("The mail server did not send this email", ex);
		}
	}

	private Transport connectSmtp() throws MessagingException
	{
		MailboxServers.Server smtp = fieldServers.smtp();
		String protocol = smtp.starttls() ? "smtp" : "smtps";
		Transport transport = Session.getInstance(properties(protocol, smtp)).getTransport(protocol);
		transport.connect(smtp.host(), smtp.port(), fieldAccount.username(), fieldAccount.password());
		return transport;
	}

	/** What to tell the user about a failed connection */
	private MailboxException failure(String inServer, Exception inProblem)
	{
		for (Throwable cause = inProblem; cause != null; cause = cause.getCause())
		{
			if (cause instanceof PublicSocketFactory.BlockedAddressException)
			{
				log.warn("Mailbox of " + fieldEmail + ": the " + inServer + " server is not on the public internet");
				return new MailboxException("The " + inServer + " server name does not lead to a public mail server", inProblem);
			}
		}
		if (inProblem instanceof AuthenticationFailedException)
		{
			return new MailboxException("The " + inServer + " mail server did not accept this login" + fieldServers.loginHint(), inProblem);
		}
		log.error("Mailbox of " + fieldEmail + " failed on the " + inServer + " server", inProblem);
		return new MailboxException("The " + inServer + " mail server could not be reached or did not answer", inProblem);
	}

	private Properties properties(String inProtocol, MailboxServers.Server inServer)
	{
		String prefix = "mail." + inProtocol + ".";
		Properties props = new Properties();
		props.put(prefix + "auth", "true");
		props.put(prefix + "ssl.checkserveridentity", "true");
		if (inServer.starttls())
		{
			props.put(prefix + "starttls.enable", "true");
			props.put(prefix + "starttls.required", "true"); // never the password over an open line
		}
		if (fieldServers.open())
		{
			props.put(prefix + "socketFactory", new PublicSocketFactory());
			props.put(prefix + "socketFactory.fallback", "false"); // or it connects without the check
		}
		props.put(prefix + "connectiontimeout", "10000");
		props.put(prefix + "timeout", "30000");
		props.put(prefix + "writetimeout", "30000");
		return props;
	}

	/** Buffered, because JavaMail's own base64 stream makes readNBytes and readAllBytes stop after 16 KB */
	static InputStream open(Part inPart) throws IOException, MessagingException
	{
		return new BufferedInputStream(inPart.getInputStream());
	}

	private Folder open(Folder inFolder, int inMode) throws MessagingException
	{
		inFolder.open(inMode);
		return inFolder;
	}

	/** The folder the server marks as \Sent, else one with a usual name, else null */
	private Folder findSent(Store inStore) throws MessagingException
	{
		Folder named = null;
		for (Folder folder : inStore.getDefaultFolder().list("*"))
		{
			if (folder instanceof IMAPFolder)
			{
				for (String attribute : ((IMAPFolder) folder).getAttributes())
				{
					if ("\\Sent".equalsIgnoreCase(attribute))
					{
						return folder;
					}
				}
			}
			if (named == null && folder.getName().matches("(?i)sent( items| messages| mail)?"))
			{
				named = folder;
			}
		}
		return named;
	}

	private MimeMessage find(Store inStore, String inId, int inMode) throws MessagingException, MailboxException
	{
		if (inId != null && inId.matches("(in|out)\\.\\d{1,18}\\.\\d{1,18}"))
		{
			String[] parts = inId.split("\\.");
			Folder folder = "in".equals(parts[0]) ? inStore.getFolder("INBOX") : findSent(inStore);
			if (folder != null)
			{
				open(folder, inMode);
				UIDFolder uids = (UIDFolder) folder;
				if (uids.getUIDValidity() == Long.parseLong(parts[1]))
				{
					Message message = uids.getMessageByUID(Long.parseLong(parts[2]));
					if (message != null)
					{
						return (MimeMessage) message;
					}
				}
			}
		}
		throw new MailboxException("This email is no longer in the mailbox");
	}

	// ---------------------------------------------------------------------
	// Messages
	// ---------------------------------------------------------------------

	private List<Message> newest(Message[] inMessages)
	{
		List<Message> all = List.of(inMessages);
		return all.subList(Math.max(0, all.size() - MAX_CONVERSATION), all.size());
	}

	private void fetch(Folder inFolder, Collection<Message> inMessages) throws MessagingException
	{
		FetchProfile profile = new FetchProfile();
		profile.add(FetchProfile.Item.ENVELOPE);
		profile.add(FetchProfile.Item.FLAGS);
		profile.add(UIDFolder.FetchProfileItem.UID);
		inFolder.fetch(inMessages.toArray(new Message[0]), profile);
	}

	private void addRows(List<JSONObject> inRows, Folder inFolder, Collection<Message> inMessages, String inDirection, Collection<String> inAddresses) throws MessagingException
	{
		fetch(inFolder, inMessages);
		UIDFolder uids = (UIDFolder) inFolder;
		String prefix = inDirection + "." + uids.getUIDValidity() + ".";
		for (Message message : inMessages)
		{
			if (message.isSet(Flags.Flag.DELETED))
			{
				continue;
			}
			// The server searches for a part of the address, so compare the whole of it here
			boolean received = "in".equals(inDirection);
			String address = match(received ? message.getFrom() : message.getRecipients(RecipientType.TO), inAddresses);
			if (address == null && !received)
			{
				address = match(message.getRecipients(RecipientType.CC), inAddresses);
			}
			if (address != null)
			{
				JSONObject row = summary(message, prefix + uids.getUID(message));
				row.put("contactaddress", address);
				inRows.add(row);
			}
		}
	}

	private String match(Address[] inFound, Collection<String> inAddresses)
	{
		if (inFound != null)
		{
			for (Address found : inFound)
			{
				String address = found instanceof InternetAddress ? ((InternetAddress) found).getAddress() : null;
				if (address != null && inAddresses.contains(address.toLowerCase()))
				{
					return address.toLowerCase();
				}
			}
		}
		return null;
	}

	private JSONArray newestFirst(List<JSONObject> inRows, int inMax)
	{
		inRows.sort((a, b) -> Instant.parse((String) b.get("date")).compareTo(Instant.parse((String) a.get("date"))));
		JSONArray rows = new JSONArray();
		rows.addAll(inRows.subList(0, Math.min(inMax, inRows.size())));
		return rows;
	}

	private JSONObject summary(Message inMessage, String inId) throws MessagingException
	{
		Date date = inMessage.getReceivedDate();
		if (date == null)
		{
			date = inMessage.getSentDate();
		}
		JSONObject json = new JSONObject();
		json.put("id", inId);
		json.put("sent", inId.startsWith("out."));
		json.put("subject", inMessage.getSubject() == null ? "" : inMessage.getSubject());
		json.put("from", display(inMessage.getFrom()));
		json.put("date", (date == null ? Instant.EPOCH : date.toInstant()).toString());
		json.put("unread", inId.startsWith("in.") && !inMessage.isSet(Flags.Flag.SEEN));
		json.put("answered", inMessage.isSet(Flags.Flag.ANSWERED));
		return json;
	}

	/** Who a reply goes to: the sender, or the same recipients again for a message the user sent */
	private Address[] replyRecipients(Message inMessage, String inId) throws MessagingException
	{
		return inId.startsWith("out.") ? inMessage.getRecipients(RecipientType.TO) : inMessage.getReplyTo();
	}

	private String display(Address[] inAddresses)
	{
		StringBuilder all = new StringBuilder();
		if (inAddresses != null)
		{
			for (Address address : inAddresses)
			{
				all.append(all.length() == 0 ? "" : ", ");
				all.append(address instanceof InternetAddress ? ((InternetAddress) address).toUnicodeString() : address.toString());
			}
		}
		return all.toString();
	}

	private String quote(Message inOriginal, String inText) throws MessagingException
	{
		String when = inOriginal.getSentDate() == null ? "" : "On " + inOriginal.getSentDate() + ", ";
		return when + display(inOriginal.getFrom()) + " wrote:\n" + inText.strip().replaceAll("(?m)^", "> ");
	}

	private String fileName(Part inPart, int inIndex)
	{
		try
		{
			String name = inPart.getFileName();
			if (name != null && !name.isBlank())
			{
				return MimeUtility.decodeText(name).replaceAll("[\\\\/\\p{Cntrl}]", "_");
			}
			return inPart.isMimeType("message/rfc822") ? "message-" + (inIndex + 1) + ".eml" : "attachment-" + (inIndex + 1);
		}
		catch (Exception ex)
		{
			return "attachment-" + (inIndex + 1);
		}
	}

	/** The readable text and the files of a message, in the order they appear */
	private static class Content
	{
		final StringBuilder text = new StringBuilder();
		final StringBuilder html = new StringBuilder();
		final List<Part> attachments = new ArrayList<>();

		void read(Part inPart) throws Exception
		{
			if (inPart.isMimeType("multipart/*") && inPart.getContent() instanceof Multipart)
			{
				Multipart parts = (Multipart) inPart.getContent();
				for (int i = 0; i < parts.getCount(); i++)
				{
					read(parts.getBodyPart(i));
				}
				return;
			}
			boolean file = Part.ATTACHMENT.equalsIgnoreCase(inPart.getDisposition()) || inPart.getFileName() != null;
			if (!file && inPart.isMimeType("text/html"))
			{
				html.append(string(inPart));
			}
			else if (!file && inPart.isMimeType("text/plain"))
			{
				text.append(string(inPart)).append("\n");
			}
			else
			{
				attachments.add(inPart);
			}
		}

		private String string(Part inPart) throws Exception
		{
			try
			{
				return String.valueOf(inPart.getContent());
			}
			catch (java.io.UnsupportedEncodingException ex)
			{
				try (InputStream in = open(inPart))
				{
					return new String(in.readAllBytes(), StandardCharsets.UTF_8);
				}
			}
		}

		/**
		 * Mail comes from strangers: only plain formatting and links are kept. Images are left out because
		 * loading them tells the sender that the mail was opened.
		 */
		void putHtml(JSONObject inJson)
		{
			Document document = Jsoup.parse(html.toString());
			inJson.put("imagesremoved", !document.select("img[src^=http]").isEmpty());
			document.select("title, style, script, [style~=(?i)display\\s*:\\s*none]").remove();
			Document.OutputSettings settings = new Document.OutputSettings().prettyPrint(false);
			Safelist allowed = Safelist.relaxed().removeTags("img");
			String clean = Jsoup.clean(document.body().html(), "", allowed, settings);
			inJson.put("html", Jsoup.parse(clean).text().isBlank() ? "" : clean);
		}

		String plain()
		{
			if (!text.toString().isBlank())
			{
				return text.toString();
			}
			Document document = Jsoup.parse(html.toString());
			document.select("title, style, script").remove();
			document.select("br").after("\n");
			document.select("p, div, tr, li, h1, h2, h3").after("\n");
			return document.wholeText().replaceAll("[ \\t]*\\R\\s*\\R\\s*", "\n\n");
		}
	}
}
