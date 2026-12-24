package org.entermediadb.ai.skills;

import java.io.File;
import java.io.InputStream;
import java.util.Base64;
import java.util.Collection;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.ai.AgentContext;
import org.entermediadb.ai.BaseSkill;
import org.entermediadb.ai.ChatMessageContext;
import org.entermediadb.ai.agentjobs.AgentJobManager;
import org.entermediadb.ai.llm.BasicLlmResponse;
import org.entermediadb.asset.Asset;
import org.entermediadb.mcp.client.OpenCodeClient;
import org.entermediadb.websocket.chat.ChatModule;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.repository.ContentItem;

/**
 * Sends every message in a user's Employee Chat to that chat's OpenCode session and shows OpenCode's work
 * as one chat message that builds up while it happens.
 *
 * Each chat channel has its own OpenCode session, found by the channel's opencodesessionid and created
 * on the first message in the user's workspace folder (see AgentWorkspace). Starting a new chat session
 * in the app makes a new channel, so it gets a new OpenCode session.
 *
 * The reply is a single chatterbox message. Its text, the tools OpenCode uses and any error are collected
 * in a VisitorQuillMessage, and every change goes to the clients as a messageappend or messagereplace patch
 * of that same message. The skill sleeps on the session's event queue, so it wakes only when OpenCode
 * says something (there is no polling), gathers events that arrive together, and sends one patch. When the
 * turn ends the finished message is saved and sent whole through the normal status update. Errors are
 * shown in the message, not hidden. The response names this step as the next one, so the following
 * message in the chat comes back here.
 */
public class VisitorChatSkill extends BaseSkill
{
	private static final Log log = LogFactory.getLog(VisitorChatSkill.class);

	protected static final long TURN_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(20);
	/** After an event, how long to gather others that arrive with it before sending a patch */
	protected static final long BATCH_MS = 200;
	/** How often the message is saved while it builds up, so a reload shows roughly what was on screen */
	protected static final long SAVE_EVERY_MS = 3000;
	/** The longest quiet wait before looking at the clock again; nothing else wakes the thread while OpenCode is silent */
	protected static final long QUIET_WAIT_MS = TimeUnit.SECONDS.toMillis(10);
	/** After this long without an event, ask OpenCode directly whether the turn is already over (its end event may have been missed) */
	protected static final long QUIET_CHECK_MS = TimeUnit.SECONDS.toMillis(10);
	/** How long to wait for the event stream to connect before sending the prompt anyway */
	protected static final long STREAM_WAIT_MS = TimeUnit.SECONDS.toMillis(5);

	/** "scenario.step", so running it also switches the chat to that scenario */
	protected static final String REQUEST_MEETING_FUNCTION = "eme_chatbot_request_meeting.eme_chatbot_request_meeting_confirm";
	protected static final String WHATSAPP_CHANNEL_TYPE = "whatsappchat";
	protected static final String VISITOR_CHAT_FUNCTION = "eme_chatbot_visitor_chat.eme_chatbot_visitor_chat_confirm";

	@Override
	public void process(AgentContext inContext)
	{
		ChatMessageContext messageContext = (ChatMessageContext) inContext;
		MultiValued usermessage = messageContext.getUserMessage();
		MultiValued agentmessage = messageContext.getAgentMessage();

		String prompt = usermessage == null ? null : usermessage.get("message");
		// A system message without text is also the one the reply goes into, so it only holds the loader
		if (usermessage != null && usermessage.getId().equals(agentmessage.getId()))
		{
			prompt = null;
		}
		if (prompt == null || prompt.trim().isEmpty())
		{
			reply(inContext, textOps("What would you like me to do?"), "What would you like me to do?", "done");
			return;
		}

		// WhatsApp gets plain text with WhatsApp's own formatting; the web chat gets Quill ops
		boolean whatsapp = isWhatsAppChat(messageContext.getChannel());
		VisitorMessage turn;
		if (whatsapp)
		{
			VisitorWhatsAppMessage whatsappTurn = new VisitorWhatsAppMessage();
			whatsappTurn.setParser((WhatsAppMessageParser) getMediaArchive().getBean("whatsAppMessageParser"));
			turn = whatsappTurn;
		}
		else
		{
			turn = new VisitorQuillMessage();
		}
		turn.setShowTools(!isVisitorChat(messageContext.getChannel()));
		try
		{
			streamTurn(messageContext, agentmessage, prompt.trim(), turn);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			log.error("Employee Chat was interrupted while waiting for OpenCode", e);
			turn.fail("Stopped waiting for OpenCode.");
		}
		catch (Exception e)
		{
			log.error("Employee Chat could not run the prompt in OpenCode", e);
			turn.fail("OpenCode could not run this: " + e.getMessage());
		}

		if (whatsapp)
		{
			String text = ((VisitorWhatsAppMessage) turn).text();
			if (text.isEmpty())
			{
				text = "OpenCode finished without saying anything.";
			}
			reply(inContext, text, text, turn.getStatus());
			return;
		}

		boolean requestMeeting = turn.isMeetingRequested() && "done".equals(turn.getStatus()) && isVisitorChat(messageContext.getChannel());
		JSONArray ops = ((VisitorQuillMessage) turn).ops();
		String plain = turn.plainText();
		if (ops.isEmpty())
		{
			plain = requestMeeting ? "Sure, you can request a meeting here." : "OpenCode finished without saying anything.";
			ops = textOps(plain);
		}
		if (!requestMeeting)
		{
			reply(inContext, ops, plain, turn.getStatus());
			return;
		}
		// The meeting scenario has no visitor chat step, so name the scenario too: the next typed message switches back
		reply(inContext, ops, plain, turn.getStatus(), VISITOR_CHAT_FUNCTION);
		getAssistantManager().sendSystemMessage(messageContext, messageContext.getChannel().get("user"), null, REQUEST_MEETING_FUNCTION);
	}

	/** Runs the prompt in the channel's session, sending the message's changes as they happen, until the turn ends */
	protected void streamTurn(ChatMessageContext inContext, MultiValued inAgentMessage, String inPrompt, VisitorMessage inTurn) throws InterruptedException
	{
		AgentJobManager manager = (AgentJobManager) getMediaArchive().getBean("agentJobManager");
		OpenCodeClient client = manager.getOpenCodeClient();
		client.connectToServer(); // listen for events before the prompt goes out
		client.awaitEventStream(STREAM_WAIT_MS);

		String sessionid = findOrCreateSession(client, inContext, inPrompt);

		BlockingQueue<JSONObject> queue = client.openEventQueue(sessionid);
		try
		{
			JSONArray files = isWhatsAppChat(inContext.getChannel()) ? imagesOf(inContext.getUserMessage()) : null;
			String promptid = client.sendPrompt(sessionid, inPrompt, files);
			inTurn.setPromptId(promptid);
			long started = System.currentTimeMillis();
			log.info("[chat] 5 sent prompt " + promptid + " to session " + sessionid + " (event stream ready: " + client.isEventStreamReady() + ")");

			long deadline = System.currentTimeMillis() + TURN_TIMEOUT_MS;
			long lastSave = System.currentTimeMillis();
			long lastEvent = System.currentTimeMillis();
			while (!inTurn.isFinished())
			{
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0)
				{
					client.abortSession(sessionid);
					inTurn.fail("OpenCode did not finish within " + TimeUnit.MILLISECONDS.toMinutes(TURN_TIMEOUT_MS) + " minutes.");
				}
				else
				{
					JSONObject event = queue.poll(Math.min(remaining, QUIET_WAIT_MS), TimeUnit.MILLISECONDS);
					if (event == null)
					{
						// Quiet. The end event can be lost (event stream reconnecting), so check OpenCode itself
						String reply = System.currentTimeMillis() - lastEvent >= QUIET_CHECK_MS ? client.finishedReplyTo(sessionid, promptid) : null;
						if (reply == null)
						{
							log.info("[chat] prompt " + promptid + " still not answered after " + (System.currentTimeMillis() - started) + "ms");
						}
						else
						{
							log.warn("Employee Chat: OpenCode session " + sessionid + " is idle but its end event never arrived (event stream ready: "
									+ client.isEventStreamReady() + "); finishing the reply from the session's messages");
							inTurn.recover(reply);
						}
						continue; // look at the deadline and wait again
					}
					lastEvent = System.currentTimeMillis();
					handle(client, sessionid, inTurn, event);

					// Others usually arrive in the same moment (text comes in bursts), so send them together
					long batchEnd = System.currentTimeMillis() + BATCH_MS;
					while (!inTurn.isFinished())
					{
						long wait = batchEnd - System.currentTimeMillis();
						JSONObject more = wait > 0 ? queue.poll(wait, TimeUnit.MILLISECONDS) : null;
						if (more == null)
						{
							break;
						}
						handle(client, sessionid, inTurn, more);
					}
				}

				// WhatsApp can't edit a sent message, so only the web chat gets patches while the turn runs
				JSONObject patch = inTurn instanceof VisitorQuillMessage ? ((VisitorQuillMessage) inTurn).nextPatch() : null;
				if (patch != null)
				{
					manager.broadcastMessagePatch(inAgentMessage, (String) patch.get("command"), (JSONArray) patch.get("ops"), ((Integer) patch.get("seq")).intValue(),
							(String) patch.get("status"));
				}
				if (inTurn instanceof VisitorQuillMessage && !inTurn.isFinished() && System.currentTimeMillis() - lastSave >= SAVE_EVERY_MS)
				{
					saveProgress(inAgentMessage, (VisitorQuillMessage) inTurn);
					lastSave = System.currentTimeMillis();
				}
			}
		}
		finally
		{
			log.info("[chat] turn over in session " + sessionid + ": " + inTurn.getOutcome());
			client.closeEventQueue(sessionid, queue);
		}
	}

	/** The images attached to a chat message, as OpenCode prompt files */
	@SuppressWarnings("unchecked")
	protected JSONArray imagesOf(Data inMessage)
	{
		JSONArray files = new JSONArray();
		Collection<Data> attachments = getMediaArchive().query("chatterboxattachment").exact("messageid", inMessage.getId()).search();
		for (Data attachment : attachments)
		{
			Asset asset = getMediaArchive().getAsset(attachment.get("assetid"));
			if (asset == null)
			{
				continue;
			}
			ContentItem original = getMediaArchive().getOriginalContent(asset);
			String name = original.getName();
			String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase();
			if (!extension.matches("jpg|jpeg|png|webp"))
			{
				continue;
			}
			try (InputStream input = original.getInputStream())
			{
				JSONObject file = new JSONObject();
				String mime = "image/" + ("jpg".equals(extension) ? "jpeg" : extension);
				file.put("uri", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(input.readAllBytes()));
				file.put("name", name);
				files.add(file);
			}
			catch (Exception e)
			{
				log.error("Could not read the attached image " + asset.getId(), e);
			}
		}
		return files;
	}

	/** Feeds one event to the message; a permission request is refused, since nobody is there to approve it */
	protected void handle(OpenCodeClient inClient, String inSessionId, VisitorMessage inTurn, JSONObject inEvent)
	{
		String type = (String) inEvent.get("type");
		if (OpenCodeClient.SUPERSEDED.equals(type))
		{
			inTurn.handOff();
		}
		else if ("permission.asked".equals(type))
		{
			JSONObject data = (JSONObject) inEvent.get("data");
			if (data != null && data.get("id") != null)
			{
				inClient.replyToPermission(inSessionId, String.valueOf(data.get("id")), "reject");
				if (inTurn.isShowTools())
				{
					inTurn.note("Not allowed here: " + data.get("action"));
				}
			}
		}
		else
		{
			inTurn.apply(inEvent);
		}
	}

	/** Saves what the message looks like so far, so a client that loads the chat mid-turn sees it */
	protected void saveProgress(MultiValued inAgentMessage, VisitorQuillMessage inTurn)
	{
		JSONObject message = new JSONObject();
		message.put("ops", inTurn.ops());
		inAgentMessage.setValue("message", message.toJSONString());
		inAgentMessage.setValue("messageplain", inTurn.plainText());
		getMediaArchive().saveData("chatterbox", inAgentMessage);
	}

	/** A chat on the public site, where the user is not logged in */
	protected boolean isVisitorChat(Data inChannel)
	{
		return ChatModule.PUBLIC_CHANNEL_TYPE.equals(inChannel.get("channeltype")) || isWhatsAppChat(inChannel);
	}

	/** A chat with someone on WhatsApp, whose replies are sent as plain text */
	protected boolean isWhatsAppChat(Data inChannel)
	{
		return WHATSAPP_CHANNEL_TYPE.equals(inChannel.get("channeltype"));
	}

	/** The channel's OpenCode session, started in the user's workspace if it has none yet (or OpenCode has lost it) */
	protected String findOrCreateSession(OpenCodeClient inClient, ChatMessageContext inContext, String inPrompt)
	{
		Data channel = inContext.getChannel();
		AgentWorkspace workspace = (AgentWorkspace) getMediaArchive().getBean("AgentWorkspace");
		String userid = workspace.workspaceUserOf(channel);
		if (isVisitorChat(channel))
		{
			Data profile = getMediaArchive().getCachedData("emeprofile", channel.get("dataid"));
			workspace.seedSalesWorkspace(getMediaArchive(), userid, profile == null ? userid : profile.getName());
		}
		File folder = workspace.folderFor(getMediaArchive(), userid);

		// A session is only reused when it works in the user's session folder. One saved from before the folders
		// moved (or started anywhere else) could still reach what it should not, so it is replaced.
		String sessionid = channel.get("opencodesessionid");
		String directory = inClient.sessionDirectory(sessionid);
		if (directory != null && new File(directory).equals(folder))
		{
			return sessionid;
		}
		if (directory != null)
		{
			log.info("OpenCode session " + sessionid + " of channel " + channel.getId() + " works in " + directory + ", not in " + folder + "; starting a new one");
		}

		String title = inPrompt.length() > 200 ? inPrompt.substring(0, 200) : inPrompt;
		JSONArray permissions = workspace.permissions(getMediaArchive(), userid);
		if (isVisitorChat(channel))
		{
			permissions.add(workspace.rule("edit", "*", "deny")); // anyone can open a visitor chat, so it changes no files
			// Only the sales bot's own skills, not the ones shared with employees
			permissions.add(workspace.rule("skill", "*", "deny"));
			for (String skill : workspace.workspaceSkills(userid))
			{
				permissions.add(workspace.rule("skill", skill, "allow"));
			}
		}
		JSONObject session = inClient.createSession(title, folder.getAbsolutePath(), permissions);
		sessionid = (String) session.get("id");
		log.info("Started OpenCode session " + sessionid + " for channel " + channel.getId() + " in " + folder);

		channel.setValue("opencodesessionid", sessionid);
		getMediaArchive().saveData("channel", channel);
		return sessionid;
	}

	@SuppressWarnings("unchecked")
	protected JSONArray textOps(String inText)
	{
		JSONObject insert = new JSONObject();
		insert.put("insert", inText.endsWith("\n") ? inText : inText + "\n");
		JSONArray ops = new JSONArray();
		ops.add(insert);
		return ops;
	}

	/**
	 * Saves and sends the finished message whole (clients that missed a patch catch up here) and keeps this
	 * step as the one that handles the next message. inStatus goes out as messagestatus.
	 */
	protected void reply(AgentContext inContext, JSONArray inOps, String inPlainText, String inStatus)
	{
		reply(inContext, inOps, inPlainText, inStatus, inContext.getCurrentAgentJobStep().getEnabledId());
	}

	@SuppressWarnings("unchecked")
	protected void reply(AgentContext inContext, JSONArray inOps, String inPlainText, String inStatus, String inNextFunction)
	{
		JSONObject message = new JSONObject();
		message.put("ops", inOps);
		reply(inContext, message.toJSONString(), inPlainText, inStatus, inNextFunction);
	}

	/** The reply as plain text, for a channel that does not use Quill, such as WhatsApp */
	protected void reply(AgentContext inContext, String inText, String inPlainText, String inStatus)
	{
		reply(inContext, inText, inPlainText, inStatus, inContext.getCurrentAgentJobStep().getEnabledId());
	}

	protected void reply(AgentContext inContext, String inMessage, String inPlainText, String inStatus, String inNextFunction)
	{
		BasicLlmResponse response = new BasicLlmResponse();
		response.setMessage(inMessage);
		response.setMessagePlain(inPlainText);
		response.setNextAutomationStep(inNextFunction);
		inContext.setLastResponse(response);
		inContext.put("messagestatus", inStatus);
		processCompleted(inContext);
	}
}
