package org.entermediadb.ai.skills;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

/**
 * Converts chat messages to WhatsApp text (*bold*, _italic_, ~strike~). A bean (whatsAppMessageParser);
 * it keeps no state.
 */
public class WhatsAppMessageParser
{
	/**
	 * Turns a message as it is saved in the chat into WhatsApp text: Quill ops ({"ops":[...]}) are
	 * converted, anything else is treated as markdown or plain text. Use this before posting to WhatsApp.
	 */
	public String parse(String inStoredMessage)
	{
		if (inStoredMessage == null)
		{
			return "";
		}
		String trimmed = inStoredMessage.trim();
		if (trimmed.startsWith("{") && trimmed.contains("\"ops\""))
		{
			try
			{
				Object parsed = new JSONParser().parse(trimmed);
				if (parsed instanceof JSONObject && ((JSONObject) parsed).get("ops") instanceof JSONArray)
				{
					return fromOps((JSONArray) ((JSONObject) parsed).get("ops"));
				}
			}
			catch (Exception e)
			{
				// not JSON after all; send it as text
			}
		}
		return markdownToWhatsApp(inStoredMessage).trim();
	}

	/** Quill ops as WhatsApp text: bold, italic, strike, links, lists and headings */
	public String fromOps(JSONArray inOps)
	{
		StringBuilder out = new StringBuilder();
		StringBuilder line = new StringBuilder();
		int number = 0; // position in the current ordered list
		for (Object o : inOps)
		{
			if (!(o instanceof JSONObject) || !(((JSONObject) o).get("insert") instanceof String))
			{
				continue; // images and other embeds have no WhatsApp text
			}
			JSONObject op = (JSONObject) o;
			JSONObject attrs = op.get("attributes") instanceof JSONObject ? (JSONObject) op.get("attributes") : new JSONObject();
			String[] parts = ((String) op.get("insert")).split("\n", -1);
			for (int i = 0; i < parts.length; i++)
			{
				if (!parts[i].isEmpty())
				{
					line.append(format(parts[i], attrs));
				}
				if (i < parts.length - 1) // a newline ends the line; its attributes are the line's
				{
					String list = (String) attrs.get("list");
					String text = line.toString();
					if ("ordered".equals(list))
					{
						text = (++number) + ". " + text;
					}
					else
					{
						number = 0;
						if ("bullet".equals(list))
						{
							text = "• " + text;
						}
						else if (attrs.get("header") != null && !text.trim().isEmpty())
						{
							text = "*" + text.trim() + "*";
						}
					}
					out.append(text).append("\n");
					line.setLength(0);
				}
			}
		}
		out.append(line);
		return out.toString().replaceAll("\n{3,}", "\n\n").trim();
	}

	protected String format(String inText, JSONObject inAttrs)
	{
		String core = inText.trim();
		if (core.isEmpty())
		{
			return inText;
		}
		String lead = inText.substring(0, inText.indexOf(core));
		String trail = inText.substring(lead.length() + core.length());
		if (inAttrs.get("link") != null && !core.equals(inAttrs.get("link")))
		{
			core = core + " (" + inAttrs.get("link") + ")";
		}
		if (Boolean.TRUE.equals(inAttrs.get("code")))
		{
			core = "`" + core + "`";
		}
		if (Boolean.TRUE.equals(inAttrs.get("strike")))
		{
			core = "~" + core + "~";
		}
		if (Boolean.TRUE.equals(inAttrs.get("italic")))
		{
			core = "_" + core + "_";
		}
		if (Boolean.TRUE.equals(inAttrs.get("bold")))
		{
			core = "*" + core + "*";
		}
		return lead + core + trail;
	}

	/** Converts markdown to WhatsApp formatting */
	public String markdownToWhatsApp(String inMarkdown)
	{
		if (inMarkdown == null || inMarkdown.isEmpty())
		{
			return "";
		}
		String text = inMarkdown;
		text = text.replaceAll("(?m)^#{1,6}\\s+(.+?)\\s*$", "*$1*"); // headings
		text = text.replaceAll("\\*\\*(.+?)\\*\\*", "*$1*"); // bold
		text = text.replaceAll("__(.+?)__", "*$1*");
		text = text.replaceAll("~~(.+?)~~", "~$1~"); // strikethrough
		text = text.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)\\s]+)\\)", "$1 ($2)"); // links
		text = text.replaceAll("(?m)^(\\s*)[-*+]\\s+", "$1• "); // bullets
		return text;
	}
}
