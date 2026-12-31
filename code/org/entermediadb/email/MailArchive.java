package org.entermediadb.email;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.entermediadb.asset.MediaArchive;
import org.openedit.Data;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;
import org.openedit.users.User;

/**
 * Copies of one user's mail in the emailmessage table. A mail that is stored again replaces its own copy.
 * Files are not copied, only their names.
 */
public class MailArchive implements MailboxClient.Keeper
{
	public static final String TABLE = "emailmessage";

	private final MediaArchive fieldArchive;
	private final User fieldUser;
	private final String fieldAccount;
	private final Map<String, Data> fieldContacts;

	/** @param inContacts by address in lower case */
	public MailArchive(MediaArchive inArchive, User inUser, String inAccount, Map<String, Data> inContacts)
	{
		fieldArchive = inArchive;
		fieldUser = inUser;
		fieldAccount = inAccount.toLowerCase();
		fieldContacts = inContacts;
	}

	/** False for a stored mail of someone else; such a record must look like it does not exist */
	public static boolean canRead(String inSearchType, Data inData, User inUser)
	{
		return !TABLE.equals(inSearchType) || (inUser != null && inUser.getId().equals(inData.get("owner")));
	}

	@Override
	public long lastUid(boolean inSent, long inValidity)
	{
		Data newest = fieldArchive.query(TABLE).exact("owner", fieldUser.getId()).exact("mailaccount", fieldAccount)
			.exact("emaildirection", direction(inSent)).exists("mailboxid").sort("dateDown").searchOne();
		String prefix = MailboxClient.prefix(inSent, inValidity);
		String place = newest == null ? null : newest.get("mailboxid");
		return place != null && place.startsWith(prefix) ? Long.parseLong(place.substring(prefix.length())) : 0;
	}

	@Override
	public Set<String> stored(boolean inSent, long inValidity, Collection<String> inKeys)
	{
		Set<String> stored = new LinkedHashSet<>();
		if (inKeys.isEmpty())
		{
			return stored;
		}
		Map<String, String> keys = new java.util.HashMap<>();
		for (String key : inKeys)
		{
			keys.put(id(inSent, key), key);
		}
		String prefix = MailboxClient.prefix(inSent, inValidity);
		HitTracker hits = fieldArchive.query(TABLE).orgroup("id", keys.keySet()).search();
		hits.enableBulkOperations();
		for (Object hit : hits)
		{
			// Without a place it was stored when it was sent, and is stored again now that it is in the sent folder
			String place = ((Data) hit).get("mailboxid");
			if (place != null && place.startsWith(prefix))
			{
				stored.add(keys.get(((Data) hit).getId()));
			}
		}
		return stored;
	}

	@Override
	public void store(MailboxClient.Mail inMail)
	{
		Searcher searcher = fieldArchive.getSearcher(TABLE);
		Data data = searcher.createNewData();
		data.setId(id(inMail.sent(), inMail.key()));
		data.setName(inMail.subject());
		data.setValue("owner", fieldUser.getId());
		data.setValue("mailaccount", fieldAccount);
		data.setValue("emaildirection", direction(inMail.sent()));
		data.setValue("emecontact", contacts(inMail));
		data.setValue("date", inMail.date() == null ? new Date() : inMail.date());
		data.setValue("fromaddress", inMail.from());
		data.setValue("toaddress", inMail.to());
		data.setValue("ccaddress", inMail.cc());
		data.setValue("messagetext", inMail.text());
		data.setValue("messagehtml", inMail.html());
		data.setValue("attachmentnames", String.join("\n", inMail.attachments()));
		data.setValue("messageid", inMail.messageId());
		data.setValue("mailboxid", inMail.mailboxId());
		searcher.saveData(data, fieldUser);
	}

	private List<String> contacts(MailboxClient.Mail inMail)
	{
		return inMail.addresses().stream().map(fieldContacts::get).filter(c -> c != null).map(Data::getId).distinct().toList();
	}

	private String direction(boolean inSent)
	{
		return inSent ? "outgoing" : "incoming";
	}

	/** The same for the same mail, so that it is never stored twice */
	private String id(boolean inSent, String inKey)
	{
		try
		{
			String all = String.join("\n", fieldUser.getId(), fieldAccount, direction(inSent), inKey);
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(all.getBytes(StandardCharsets.UTF_8)));
		}
		catch (GeneralSecurityException ex)
		{
			throw new IllegalStateException(ex);
		}
	}
}
