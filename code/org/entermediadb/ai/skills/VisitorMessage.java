package org.entermediadb.ai.skills;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.json.simple.JSONObject;

/**
 * One chat message built up from the OpenCode events of a turn, whatever channel it is delivered on.
 *
 * Reply text, the tools OpenCode used and any error are kept in the order they happened. How the message
 * is shown is up to the subclass: {@link VisitorQuillMessage} for the web chat, {@link VisitorWhatsAppMessage}
 * for WhatsApp.
 *
 * Not thread safe; one thread feeds events and asks for the message.
 */
public abstract class VisitorMessage
{
	private static final Log log = LogFactory.getLog(VisitorMessage.class);

	/** The sales bot skill replies with this to open the meeting request form; it is never shown */
	public static final String MEETING_MARKER = "[[request_meeting]]";

	/** A piece of the message: reply text (markdown), a line about a tool, or an error */
	protected static class Segment
	{
		String kind; // text, tool, note or error
		StringBuilder text = new StringBuilder(); // text and error
		String tool; // tool name
		String target; // what the tool works on, such as a file name
		String failure; // why the tool failed
		boolean done; // the tool finished
	}

	protected final List<Segment> fieldSegments = new ArrayList<Segment>();
	protected final Map<String, Segment> fieldByKey = new HashMap<String, Segment>();

	protected boolean fieldShowTools = true;

	protected String fieldPromptId; // the prompt this message answers
	protected boolean fieldTurnStarted; // OpenCode has taken up that prompt, so an earlier turn's end can't finish this one
	protected boolean fieldFinished;
	protected String fieldOutcome; // succeeded, failed or interrupted
	protected Segment fieldOpenText; // the reply text that is still arriving

	// ---------------------------------------------------------------------
	// Events
	// ---------------------------------------------------------------------

	/** Whether the message has a line for each tool OpenCode uses; off for visitors, who should not see them */
	public void setShowTools(boolean inShowTools)
	{
		fieldShowTools = inShowTools;
	}

	public boolean isShowTools()
	{
		return fieldShowTools;
	}

	/** The id OpenCode gave the prompt this message answers; the turn starts when OpenCode delivers that prompt */
	public void setPromptId(String inPromptId)
	{
		fieldPromptId = inPromptId;
	}

	/** Whether text that arrives before this message's own prompt is taken up is shown (it answers an earlier prompt) */
	protected boolean isShowEarlierWork()
	{
		return true;
	}

	/** Applies one OpenCode event for this session; events that do not change the message are ignored */
	public void apply(JSONObject inEvent)
	{
		String type = string(inEvent.get("type"));
		JSONObject data = object(inEvent.get("data"));
		if (type == null || data == null || fieldFinished)
		{
			return;
		}
		if ("session.inbox.delivered".equals(type))
		{
			// The session may still be busy with an earlier prompt, so only our own starts the turn
			if (fieldPromptId != null && fieldPromptId.equals(string(data.get("inboxID"))))
			{
				fieldTurnStarted = true;
				log.info("[chat] 6 OpenCode took up prompt " + fieldPromptId);
			}
			else
			{
				log.info("[chat] OpenCode took up another prompt " + data.get("inboxID") + " while waiting for " + fieldPromptId);
			}
			return;
		}
		if (!fieldTurnStarted && !isShowEarlierWork())
		{
			if ("session.text.ended".equals(type) || type.matches("session\\.execution\\.(succeeded|failed|interrupted)"))
			{
				log.info("[chat] ignored " + type + " of an earlier turn while waiting for prompt " + fieldPromptId);
			}
			return;
		}
		switch (type)
		{
		case "session.text.delta":
			Segment arriving = textSegment(data);
			if (data.get("delta") != null)
			{
				arriving.text.append(string(data.get("delta")));
			}
			fieldOpenText = arriving; // open until its ended event
			break;
		case "session.text.ended":
			// The ended event carries the whole part, so it corrects anything a delta missed
			Segment part = textSegment(data);
			if (data.get("text") != null)
			{
				part.text = new StringBuilder(string(data.get("text")));
			}
			if (fieldOpenText == part)
			{
				fieldOpenText = null;
			}
			break;
		case "session.tool.input.started":
			toolSegment(data).tool = string(data.get("name"));
			break;
		case "session.tool.called":
			toolSegment(data).target = describe(object(data.get("input")));
			break;
		case "session.tool.success":
			toolSegment(data).done = true;
			break;
		case "session.tool.failed":
			Segment tool = toolSegment(data);
			tool.done = true;
			JSONObject error = object(data.get("error"));
			tool.failure = error != null && error.get("message") != null ? string(error.get("message")) : "failed";
			break;
		case "session.execution.succeeded":
			finish("succeeded", null);
			break;
		case "session.execution.failed":
			JSONObject failure = object(data.get("error"));
			finish("failed", failure != null && failure.get("message") != null ? string(failure.get("message")) : "OpenCode reported an error");
			break;
		case "session.execution.interrupted":
			finish("interrupted", "The session was interrupted before it finished");
			break;
		default:
			break;
		}
	}

	/** Ends the message with an error that did not come from an event, such as a timeout or a refused prompt */
	public void fail(String inMessage)
	{
		if (!fieldFinished)
		{
			fieldTurnStarted = true;
			finish("failed", inMessage);
		}
	}

	/** Ends this message because a newer message in the chat took over the session; the reply continues there */
	public void handOff()
	{
		if (!fieldFinished)
		{
			fieldTurnStarted = true;
			note("Continued in the next reply.");
			finish("superseded", null);
		}
	}

	/**
	 * Ends the message with the reply read back from OpenCode, for a turn whose end event never arrived.
	 * Only fills in the text when no reply text came through the events.
	 */
	public void recover(String inReplyText)
	{
		if (fieldFinished)
		{
			return;
		}
		boolean hasText = false;
		for (Segment segment : fieldSegments)
		{
			if ("text".equals(segment.kind) && segment.text.length() > 0)
			{
				hasText = true;
			}
		}
		if (!hasText && inReplyText != null && !inReplyText.isEmpty())
		{
			Segment text = new Segment();
			text.kind = "text";
			text.text.append(inReplyText);
			fieldSegments.add(text);
		}
		fieldTurnStarted = true;
		finish("succeeded", null);
	}

	/** Adds a muted line of its own, such as why a tool was refused */
	public void note(String inText)
	{
		Segment note = new Segment();
		note.kind = "note";
		note.text.append(inText);
		fieldSegments.add(note);
	}

	protected void finish(String inOutcome, String inError)
	{
		if (!fieldTurnStarted)
		{
			log.info("[chat] ignored the end of an earlier turn while waiting for prompt " + fieldPromptId);
			return; // the end of an earlier turn, not ours
		}
		fieldFinished = true;
		log.info("[chat] 7 prompt " + fieldPromptId + " finished: " + inOutcome + (inError == null ? "" : " (" + inError + ")") + ", " + plainText().length() + " characters");
		fieldOutcome = inOutcome;
		fieldOpenText = null;
		if (inError != null)
		{
			Segment error = new Segment();
			error.kind = "error";
			error.text.append(inError);
			fieldSegments.add(error);
		}
	}

	protected Segment textSegment(JSONObject inData)
	{
		String key = "text:" + string(inData.get("assistantMessageID")) + ":" + string(inData.get("ordinal"));
		Segment segment = fieldByKey.get(key);
		if (segment == null)
		{
			segment = new Segment();
			segment.kind = "text";
			fieldByKey.put(key, segment);
			fieldSegments.add(segment);
		}
		return segment;
	}

	protected Segment toolSegment(JSONObject inData)
	{
		String key = "tool:" + string(inData.get("id"));
		Segment segment = fieldByKey.get(key);
		if (segment == null)
		{
			segment = new Segment();
			segment.kind = "tool";
			fieldByKey.put(key, segment);
			fieldSegments.add(segment);
		}
		return segment;
	}

	/** What a tool is working on, from its input. Paths are cut to the file name so the server's folders never show. */
	protected String describe(JSONObject inInput)
	{
		if (inInput == null)
		{
			return null;
		}
		for (String key : new String[] { "path", "filePath", "file_path", "pattern", "url", "query" })
		{
			String value = string(inInput.get(key));
			if (value == null || value.isEmpty())
			{
				continue;
			}
			if (key.toLowerCase().contains("path"))
			{
				value = new File(value).getName();
			}
			return value.length() > 60 ? value.substring(0, 60) + "…" : value;
		}
		return null;
	}

	// ---------------------------------------------------------------------
	// The message
	// ---------------------------------------------------------------------

	public boolean isFinished()
	{
		return fieldFinished;
	}

	public String getOutcome()
	{
		return fieldOutcome;
	}

	/** done, error, streaming (reply text still arriving) or working (anything else, such as a tool running) */
	public String getStatus()
	{
		if (fieldFinished)
		{
			return "succeeded".equals(fieldOutcome) || "superseded".equals(fieldOutcome) ? "done" : "error";
		}
		return fieldOpenText != null ? "streaming" : "working";
	}

	/** The reply text without formatting, for previews and notifications */
	public String plainText()
	{
		StringBuilder plain = new StringBuilder();
		for (Segment segment : fieldSegments)
		{
			if ("text".equals(segment.kind) || "error".equals(segment.kind))
			{
				if (plain.length() > 0)
				{
					plain.append("\n");
				}
				plain.append("text".equals(segment.kind) ? visibleText(segment) : segment.text);
			}
		}
		return plain.toString().trim();
	}

	/** Whether the reply asks for the meeting request form */
	public boolean isMeetingRequested()
	{
		for (Segment segment : fieldSegments)
		{
			if ("text".equals(segment.kind) && segment.text.indexOf(MEETING_MARKER) >= 0)
			{
				return true;
			}
		}
		return false;
	}

	/** Reply text without the meeting marker, including one that has only partly arrived */
	protected String visibleText(Segment inSegment)
	{
		String text = inSegment.text.toString().replace(MEETING_MARKER, "");
		if (inSegment == fieldOpenText)
		{
			for (int length = MEETING_MARKER.length() - 1; length > 0; length--)
			{
				if (text.endsWith(MEETING_MARKER.substring(0, length)))
				{
					text = text.substring(0, text.length() - length);
					break;
				}
			}
		}
		return text.trim().isEmpty() ? "" : text;
	}

	protected String toolLine(Segment inTool)
	{
		StringBuilder line = new StringBuilder(inTool.tool == null ? "tool" : inTool.tool);
		if (inTool.target != null)
		{
			line.append(" ").append(inTool.target);
		}
		if (inTool.failure != null)
		{
			line.append(" — ").append(inTool.failure);
		}
		else if (!inTool.done)
		{
			line.append("…");
		}
		return line.toString();
	}

	protected static String string(Object inValue)
	{
		return inValue == null ? null : inValue.toString();
	}

	protected static JSONObject object(Object inValue)
	{
		return inValue instanceof JSONObject ? (JSONObject) inValue : null;
	}
}
