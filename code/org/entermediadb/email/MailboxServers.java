package org.entermediadb.email;

/**
 * Where a mailbox is read (IMAP) and sent from (SMTP).
 *
 * @param open false for the address that the administrator set; true when it came from a user, who must
 *             not be able to reach servers inside our own network with it
 */
public record MailboxServers(Server imap, Server smtp, boolean open)
{
	/** Always encrypted: from the start, or with STARTTLS before the password is sent */
	public record Server(String host, int port, boolean starttls)
	{
	}

	/** What the user asked for. The ports follow from the security, so no other service can be reached. */
	public static MailboxServers custom(String inImapHost, boolean inImapStarttls, String inSmtpHost, boolean inSmtpStarttls) throws MailboxException
	{
		return new MailboxServers(new Server(host(inImapHost), inImapStarttls ? 143 : 993, inImapStarttls), //
			new Server(host(inSmtpHost), inSmtpStarttls ? 587 : 465, inSmtpStarttls), true);
	}

	/** The servers of a large mail provider, or null when the address belongs to none of them */
	public static MailboxServers known(String inEmail) throws MailboxException
	{
		String domain = inEmail.substring(inEmail.lastIndexOf('@') + 1).toLowerCase();
		if (domain.matches("(outlook|hotmail|live|msn)\\.[a-z.]+"))
		{
			throw noPasswords();
		}
		if (domain.matches("(gmail|googlemail)\\.com"))
		{
			return custom("imap.gmail.com", false, "smtp.gmail.com", false);
		}
		if (domain.matches("yahoo\\.[a-z.]+|ymail\\.com|rocketmail\\.com"))
		{
			return custom("imap.mail.yahoo.com", false, "smtp.mail.yahoo.com", false);
		}
		if (domain.equals("aol.com"))
		{
			return custom("imap.aol.com", false, "smtp.aol.com", false);
		}
		if (domain.matches("(icloud|me|mac)\\.com"))
		{
			return custom("imap.mail.me.com", false, "smtp.mail.me.com", true);
		}
		if (domain.matches("fastmail\\.(com|fm)"))
		{
			return custom("imap.fastmail.com", false, "smtp.fastmail.com", false);
		}
		return null;
	}

	/** True when a login would go to the same machines, so a saved password may be used again */
	public static boolean sameHosts(MailboxServers inOne, MailboxServers inOther)
	{
		if (inOne == null || inOther == null)
		{
			return inOne == inOther;
		}
		return inOne.imap().host().equals(inOther.imap().host()) && inOne.smtp().host().equals(inOther.smtp().host());
	}

	/** Extra help after a refused login: these providers do not take the normal password */
	public String loginHint()
	{
		String host = imap.host();
		String page = host.endsWith(".gmail.com") ? "myaccount.google.com/apppasswords" : //
			host.endsWith(".yahoo.com") || host.endsWith(".aol.com") ? "the security page of your account" : //
				host.endsWith(".me.com") ? "account.apple.com" : //
					host.endsWith(".fastmail.com") ? "the security settings of Fastmail" : null;
		return page == null ? "" : ". Use an app password instead of your normal password; you can make one at " + page;
	}

	/** Gmail puts sent mail in the sent folder by itself */
	public boolean savesSentMail()
	{
		return smtp.host().matches("smtp\\.(gmail|googlemail)\\.com");
	}

	private static String host(String inHost) throws MailboxException
	{
		String host = inHost.trim().toLowerCase();
		if (host.length() > 253 || !host.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+"))
		{
			throw new MailboxException("Enter the names of the incoming and outgoing mail server, such as imap.example.com");
		}
		if (host.matches("(.*\\.)?(outlook|office365)\\.com"))
		{
			throw noPasswords();
		}
		return host;
	}

	private static MailboxException noPasswords()
	{
		return new MailboxException("Outlook and Microsoft 365 mail cannot be connected yet: Microsoft does not accept passwords from other apps");
	}
}
