package org.entermediadb.ai.skills;

/**
 * A {@link VisitorMessage} shown on WhatsApp: plain text with WhatsApp's own formatting (*bold*, _italic_).
 *
 * text() is the whole message so far. WhatsApp cannot edit a sent message, so the caller sends text() once
 * the message is finished.
 */
public class VisitorWhatsAppMessage extends VisitorMessage
{
	protected WhatsAppMessageParser fieldParser;

	public VisitorWhatsAppMessage()
	{
		setShowTools(false); // visitors don't see tool lines
	}

	/** The parser bean (whatsAppMessageParser) that converts reply markdown to WhatsApp formatting */
	public WhatsAppMessageParser getParser()
	{
		return fieldParser;
	}

	public void setParser(WhatsAppMessageParser inParser)
	{
		fieldParser = inParser;
	}

	/** A sent message can't be corrected, so it holds only the answer to its own prompt */
	@Override
	protected boolean isShowEarlierWork()
	{
		return false;
	}

	/** The whole message so far, as WhatsApp text */
	public String text()
	{
		StringBuilder out = new StringBuilder();
		for (Segment segment : fieldSegments)
		{
			String piece = null;
			switch (segment.kind)
			{
			case "text":
				piece = getParser().markdownToWhatsApp(visibleText(segment));
				break;
			case "tool":
				if (fieldShowTools)
				{
					piece = "_" + toolLine(segment) + "_";
				}
				break;
			case "note":
				piece = "_" + segment.text + "_";
				break;
			case "error":
				piece = "*" + segment.text + "*";
				break;
			default:
				break;
			}
			if (piece == null || piece.trim().isEmpty())
			{
				continue;
			}
			if (out.length() > 0)
			{
				out.append("\n");
			}
			out.append(piece.trim());
		}
		return out.toString();
	}
}
