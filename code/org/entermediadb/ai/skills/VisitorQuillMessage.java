package org.entermediadb.ai.skills;

import org.entermediadb.markdown.MarkdownToQuill;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

/**
 * A {@link VisitorMessage} shown in the web chat as Quill ops. ops() is the
 * whole message as Quill ops. nextPatch() says what changed since the last patch: a messageappend when
 * the message only grew at the end, otherwise a messagereplace with the whole message. The caller
 * broadcasts that, and the finished message is the same ops().
 */
public class VisitorQuillMessage extends VisitorMessage
{
	public static final String APPEND = "messageappend";
	public static final String REPLACE = "messagereplace";

	protected static final String NOTE_COLOR = "#777777";
	protected static final String ERROR_COLOR = "#c62828";

	protected final MarkdownToQuill fieldMarkdown = new MarkdownToQuill();

	protected JSONArray fieldSentOps = new JSONArray();
	protected String fieldSentStatus;
	protected int fieldSeq;

	// ---------------------------------------------------------------------
	// The message
	// ---------------------------------------------------------------------

	/** The whole message so far as Quill ops */
	@SuppressWarnings("unchecked")
	public JSONArray ops()
	{
		JSONArray ops = new JSONArray();
		for (Segment segment : fieldSegments)
		{
			switch (segment.kind)
			{
			case "text":
				String visible = visibleText(segment);
				if (!visible.isEmpty())
				{
					ops.addAll(fieldMarkdown.toOps(visible));
				}
				break;
			case "tool":
				if (fieldShowTools)
				{
					ops.addAll(line(toolLine(segment), false));
				}
				break;
			case "note":
				ops.addAll(line(segment.text.toString(), false));
				break;
			case "error":
				ops.addAll(line(segment.text.toString(), true));
				break;
			default:
				break;
			}
		}
		return ops;
	}

	/** A one-line note in muted type (or red for an error), ended by an ordinary newline */
	@SuppressWarnings("unchecked")
	protected JSONArray line(String inText, boolean inError)
	{
		JSONObject attributes = new JSONObject();
		if (inError)
		{
			attributes.put("bold", Boolean.TRUE);
		}
		else
		{
			attributes.put("italic", Boolean.TRUE);
		}
		attributes.put("color", inError ? ERROR_COLOR : NOTE_COLOR);
		JSONObject text = new JSONObject();
		text.put("insert", inText);
		text.put("attributes", attributes);
		JSONObject newline = new JSONObject();
		newline.put("insert", "\n");
		JSONArray ops = new JSONArray();
		ops.add(text);
		ops.add(newline);
		return ops;
	}

	// ---------------------------------------------------------------------
	// Patches
	// ---------------------------------------------------------------------

	/**
	 * What to broadcast now, or null when nothing changed since the last patch. The result holds
	 * {@code command} (messageappend or messagereplace), {@code ops}, {@code seq} (1, 2, 3... per message, so a
	 * client can tell it missed one) and {@code status}.
	 */
	@SuppressWarnings("unchecked")
	public JSONObject nextPatch()
	{
		JSONArray ops = ops();
		String status = getStatus();
		if (ops.isEmpty() && fieldSentOps.isEmpty())
		{
			return null; // nothing to show yet; leave the "Working..." message alone rather than blank it
		}
		boolean opsChanged = !ops.equals(fieldSentOps);
		if (!opsChanged && status.equals(fieldSentStatus))
		{
			return null;
		}

		JSONObject patch = new JSONObject();
		boolean grewAtTheEnd = !fieldSentOps.isEmpty() && ops.size() >= fieldSentOps.size() && ops.subList(0, fieldSentOps.size()).equals(fieldSentOps);
		if (grewAtTheEnd)
		{
			patch.put("command", APPEND);
			JSONArray added = new JSONArray();
			added.addAll(ops.subList(fieldSentOps.size(), ops.size()));
			patch.put("ops", added);
		}
		else
		{
			patch.put("command", REPLACE);
			patch.put("ops", ops);
		}
		patch.put("seq", Integer.valueOf(++fieldSeq));
		patch.put("status", status);

		fieldSentOps = ops;
		fieldSentStatus = status;
		return patch;
	}
}
