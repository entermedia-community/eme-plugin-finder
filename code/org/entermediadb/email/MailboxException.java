package org.entermediadb.email;

/** A mailbox problem whose message can be shown to the user as it is. */
public class MailboxException extends Exception
{
	private static final long serialVersionUID = 1L;

	public MailboxException(String inMessage)
	{
		super(inMessage);
	}

	public MailboxException(String inMessage, Throwable inCause)
	{
		super(inMessage, inCause);
	}
}
