package org.entermediadb.whatsapp;

import java.io.File;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.util.EntityUtils;
import org.entermediadb.ai.BaseAiManager;
import org.entermediadb.ai.skills.WhatsAppMessageParser;
import org.entermediadb.asset.Asset;
import org.entermediadb.websocket.chat.ChatBroadcastListener;
import org.entermediadb.websocket.chat.ChatServer;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.OpenEditException;
import org.openedit.WebPageRequest;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;
import org.openedit.repository.ContentItem;
import org.openedit.users.User;
import org.openedit.util.HttpSharedConnection;

public class WhatsAppManager extends BaseAiManager implements ChatBroadcastListener
{
	private static final Log log = LogFactory.getLog(WhatsAppManager.class);

	protected HttpSharedConnection fieldConnection;
	protected String fieldConnectionToken;
	protected Data fieldServerData;

	/** Ids of the last messages taken in. Meta sends a webhook again when it is unsure the first one arrived */
	protected final Set<String> fieldReceivedIds = Collections.synchronizedSet(Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Boolean> inEldest)
		{
			return size() > 5000;
		}
	}));

	// to be moved to config later

	// Use a ngrok URL for local development.
	// ngrok http 8080 --url [[ngrok-free.app]]

	// Shakil's https://66d2-103-58-74-150.ngrok-free.app/mediadb/services/whatsapp/webhook.html
	// Cristobal https://66d2-103-58-74-150.ngrok-free.app/mediadb/services/whatsapp/webhook.html


	public String getAccessToken()
	{
		return getServerData().get("accesstoken");
	}

	public String getVerifyToken()
	{
		return getServerData().get("verifytoken");
	}

	/** The Graph API base URL; point it at tools/whatsapp-mock to test locally */
	public String getServerRoot()
	{
		//return "http://localhost:9090/v25.0";
		 
		String serverroot = getServerData().get("serverroot");
		if (serverroot == null || serverroot.isBlank())
		{
			return "https://graph.facebook.com/v25.0";
		}
		return serverroot;
		
	}

	public String getPhoneNumberId()
	{
		return getServerData().get("serverapikey");
	}

	

	public Data getServerData()
	{
		if (fieldServerData == null)
		{
			fieldServerData = getMediaArchive().getCachedData("aiserver", "metagraph");
		}
		return fieldServerData;
	}

	public void verifyWebhook(WebPageRequest inReq)
	{
		String mode = inReq.getRequestParameter("hub.mode");
		String token = inReq.getRequestParameter("hub.verify_token");
		String challenge = inReq.getRequestParameter("hub.challenge");

		if ("subscribe".equals(mode) && getVerifyToken().equals(token))
		{
			log.info("Webhook verified successfully.");
			inReq.getResponse().setStatus(200);
			try
			{
				inReq.getResponse().setContentType("application/json");
				inReq.putPageValue("challenge", challenge);
			}
			catch (OpenEditException e)
			{
				log.error("Error writing challenge to response", e);
			}
		}
		else
		{
			log.warn("Webhook verification failed. Invalid token.");
			inReq.getResponse().setStatus(403);
		}
	}

	public void loadTargetEntity(WebPageRequest inReq)
	{
		Map body = inReq.getJsonRequest();

		if (body == null || body.get("object") == null)
		{
			inReq.getResponse().setStatus(404);
			return;
		}

		WhatsAppMessage whatsappmessage = new WhatsAppMessage(body);

		if (whatsappmessage.getSenderPhone() == null)
		{
			//Keep alive?
			inReq.getResponse().setStatus(200);
			return;
		}

		inReq.putPageValue("whatsappmessage", whatsappmessage);

		String messageid = whatsappmessage.getMessageId();
		if (messageid != null && !fieldReceivedIds.add(messageid))
		{
			// Answering it again would also put every later reply one message behind
			log.info("[chat] skipping WhatsApp message " + messageid + ", it was already received");
			inReq.getResponse().setStatus(200);
			return;
		}

		String senderPhone = normalizePhoneDigits(whatsappmessage.getSenderPhone());
		String projectPhone = normalizePhoneDigits(whatsappmessage.getDisplayPhoneNumber());

		log.info("[chat] 1 received " + messageid + " type " + whatsappmessage.getMessageType());

		if (senderPhone == null || senderPhone.isEmpty())
		{
			log.warn("Received message without a sender phone number");
			inReq.getResponse().setStatus(404);
			return;
		}

		Data user = findByPhone("user", "phonenumber", senderPhone);
		if (user == null)
		{
			User newuser = getMediaArchive().getUserManager().createUser(null);
			newuser.setValue("phonenumber", senderPhone);
			newuser.setValue("creationdate", new Date());
			newuser.setEnabled(true);
			getMediaArchive().getUserManager().saveUser(newuser);
			user = newuser;
		}
		if (user == null)
		{
			log.error("No user or failed to create" + " for WhatsApp message from phone number: " + senderPhone);
			return;
		}

		inReq.putPageValue("channeluser", user);
		inReq.setRequestParameter("channeluserid", user.getId());

		String chatsearchtype = "emeprofile";

		Data emeprofile = findByPhone(chatsearchtype, "whatsappphonenumber", projectPhone);
		if (emeprofile == null)
		{
			log.warn("Received message for unknown " + chatsearchtype + " phone number: " + projectPhone);
			inReq.getResponse().setStatus(404);
			return;
		}

		inReq.setRequestParameter("channeldatamodule", "emeprofile");
		inReq.setRequestParameter("dataid", emeprofile.getId());
		inReq.putPageValue("channeltype", "whatsappchat");
		inReq.setRequestParameter("channeltype", "whatsappchat");

		log.info("Channel set.");

		String profile_startup_scenario = emeprofile.get("startup_scenario");
		if (profile_startup_scenario == null)
		{
			profile_startup_scenario = "eme_chatbot_visitor_chat.eme_chatbot_visitor_chat_confirm";
		}
		inReq.setRequestParameter("channel_startup_scenario", profile_startup_scenario);

	}


	public void saveMessage(WebPageRequest inReq)
	{
		boolean saved = false;
		WhatsAppMessage whatsappmessage= (WhatsAppMessage) inReq.getPageValue("whatsappmessage");
		try
		{
		
			if (whatsappmessage.getMessageId() != null)
			{
				// On its own thread, so a slow answer from Meta can't hold up the webhook
				getMediaArchive().getExecutorManager().execute(() -> sendTypingIndicator(whatsappmessage.getMessageId()));
			}

			// AssistantManager assistantManager = (AssistantManager)
			// getMediaArchive().getBean("assistantManager");
			// String applicationid = getMediaArchive().getCatalogSettingValue("mediadbappid");
			// ChatMessageContext context = assistantManager.loadChatContext(applicationid, channel);

			MultiValued chatterboxMessage = (MultiValued) getMediaArchive().getSearcher("chatterbox").createNewData();
			User user = (User) inReq.getPageValue("channeluser");
			chatterboxMessage.setValue("user", user.getId());
			Data channel = (Data) inReq.getPageValue("currentchannel");
			chatterboxMessage.setValue("channel", channel.getId());
			chatterboxMessage.setValue("date", new Date());
			chatterboxMessage.setValue("dataid", channel.get("dataid"));

			String messagetext = whatsappmessage.getMessageText();

			Asset image = null;
			if (whatsappmessage.getMediaId() != null)
			{
				image = saveImage(whatsappmessage, channel.getId(), user.getId());
				if (messagetext == null || messagetext.isBlank())
				{
					// A system message without text is taken as the reply's own slot, so it needs some
					messagetext = "(The customer sent a photo without a caption)";
				}
				if (image == null)
				{
					messagetext = messagetext + "\n(Their photo could not be downloaded)";
				}
			}
			chatterboxMessage.setValue("message", messagetext);
			chatterboxMessage.setValue("messagetype", "system");
			chatterboxMessage.setValue("chatmessagestatus", "received");
			
			chatterboxMessage.setValue("functionname", channel.get("startup_scenario"));
			
			//chatterboxMessage.setValue("agentcontextvalues", "{\"currentscenario\":\"eme_chatbot_visitor_chat\"}");
			getMediaArchive().getSearcher("chatterbox").saveData(chatterboxMessage);
			saved = true;
			log.info("[chat] 2 saved " + whatsappmessage.getMessageId() + " as message " + chatterboxMessage.getId() + " in channel " + channel.getId());

			if (image != null)
			{
				Data attachment = getMediaArchive().getSearcher("chatterboxattachment").createNewData();
				attachment.setValue("date", new Date());
				attachment.setValue("messageid", chatterboxMessage.getId());
				attachment.setValue("user", user.getId());
				attachment.setValue("assetid", image.getId());
				getMediaArchive().saveData("chatterboxattachment", attachment);
			}

			getChatServer().broadcastMessage(getMediaArchive().getCatalogId(), chatterboxMessage);
			//getMediaArchive().fireSharedMediaEvent("llm/monitorchats");

		}
		finally
		{
			if (!saved && whatsappmessage.getMessageId() != null)
			{
				fieldReceivedIds.remove(whatsappmessage.getMessageId()); // not taken in, so let Meta try again
			}

			// Meta requires a 200 OK response within seconds, or they will retry sending the payload.
			inReq.getResponse().setStatus(200);
		}
	}


	/*Data loadChannel()
	{

		Data channel = getMediaArchive().query("channel").exact("searchtype", chatsearchtype).exact("user", userid).exact("dataid", emeprofile.getId()).searchOne();

			boolean firstmessage = false;
			if (channel == null)
			{
				channel = getMediaArchive().getSearcher("channel").createNewData();
				channel.setValue("dataid", emeprofile.getId());
				channel.setValue("searchtype", chatsearchtype);
				channel.setValue("user", userid);
				channel.setValue("date", new Date());
				channel.setValue("channeltype", "whatsappchat");

				String profile_startup_scenario = emeprofile.get("startup_scenario");
				if (profile_startup_scenario == null)
				{
					profile_startup_scenario = "eme_chatbot_visitor_chat.eme_chatbot_visitor_chat_confirm";
				}

				channel.setValue("startup_scenario", profile_startup_scenario);
				firstmessage = true;
			}
			channel.setValue("refreshdate", new Date());

			getMediaArchive().getSearcher("channel").saveData(channel);

			return channel;
	}
*/
	/** Downloads the message's image and saves it as an asset; null if that fails */
	protected Asset saveImage(WhatsAppMessage inMessage, String inChannelId, String inUserId)
	{
		try
		{
			// Meta gives a short lived url for the media id; both requests need the access token
			Map media = getConnection().parseMap(getConnection().sharedGet(getServerRoot() + "/" + inMessage.getMediaId()));
			if (media == null || media.get("url") == null)
			{
				log.error("No download url for WhatsApp media " + inMessage.getMediaId());
				return null;
			}
			byte[] bytes = download((String) media.get("url"));

			String extension = "jpg";
			if ("image/png".equals(inMessage.getMimeType()))
			{
				extension = "png";
			}
			else if ("image/webp".equals(inMessage.getMimeType()))
			{
				extension = "webp";
			}
			String sourcepath = "whatsapp/" + new SimpleDateFormat("yyyy/MM").format(new Date()) + "/" + inChannelId + "/" + inMessage.getMediaId().replaceAll("[^A-Za-z0-9_-]", "") + "." + extension;

			Asset asset = (Asset) getMediaArchive().getAssetSearcher().createNewData();
			asset.setSourcePath(sourcepath);
			ContentItem original = getMediaArchive().getOriginalContent(asset);
			File file = new File(original.getAbsolutePath());
			Files.createDirectories(file.getParentFile().toPath());
			Files.write(file.toPath(), bytes);

			asset = getMediaArchive().getAssetManager().findAssetSource(asset).createAsset(asset, original, new HashMap(), sourcepath, false, getMediaArchive().getUser(inUserId));
			asset.setProperty("importstatus", "created");
			getMediaArchive().saveAsset(asset);
			getMediaArchive().fireSharedMediaEvent("importing/assetscreated");
			return asset;
		}
		catch (Exception e)
		{
			log.error("Could not save WhatsApp image " + inMessage.getMediaId(), e);
			return null;
		}
	}

	protected byte[] download(String inUrl) throws Exception
	{
		CloseableHttpResponse resp = getConnection().sharedGet(inUrl);
		try
		{
			int status = resp.getStatusLine().getStatusCode();
			if (status != 200)
			{
				throw new OpenEditException("Media download failed with status " + status);
			}
			return EntityUtils.toByteArray(resp.getEntity());
		}
		finally
		{
			getConnection().release(resp);
		}
	}

	public WhatsAppMessageParser getMessageParser()
	{
		return (WhatsAppMessageParser) getMediaArchive().getBean("whatsAppMessageParser");
	}

	protected ChatServer fieldChatServer;

	public ChatServer getChatServer()
	{
		if (fieldChatServer == null)
		{
			fieldChatServer = (ChatServer) getMediaArchive().getBean("chatServer");
			fieldChatServer.addChatBroadcastListener(this);
		}
		return fieldChatServer;
	}

	protected Data findByPhone(String inSearchType, String inField, String inDigits)
	{
		if (inDigits == null || inDigits.isEmpty())
		{
			return null;
		}
		inDigits = normalizeWhatsAppPhone(inDigits); // Normalize whatsapp phone number to E.164 format

		Searcher searcher = getMediaArchive().getSearcher(inSearchType);
		Data exacthit = searcher.query().exact(inField, inDigits).searchOne();
		if (exacthit != null)
		{
			return exacthit;
		}
		// Stored numbers may be formatted (+, spaces, dashes); term queries do not
		// analyze values, so fall back to comparing digits only on both sides.
		HitTracker hits = searcher.query().exists(inField).search();
		for (Iterator iter = hits.iterator(); iter.hasNext();)
		{
			Data hit = (Data) iter.next();
			if (inDigits.equals(normalizePhoneDigits(hit.get(inField))))
			{
				return searcher.loadData(hit);
			}
		}
		return null;
	}

	protected String normalizePhoneDigits(String inPhone)
	{
		if (inPhone == null)
		{
			return null;
		}
		return inPhone.replaceAll("[^0-9]", "");
	}

	/**
	 * Normalizes a WhatsApp webhook phone number (wa_id / from) into standard E.164 format. Handles
	 * Mexico (+521 -> +52), Argentina (+549 -> +54), and Brazil (+55 9th mobile digit).
	 *
	 * @param rawPhone Raw number from WhatsApp webhook (e.g., "5215512345678")
	 * @return Normalized E.164 phone number (e.g., "+525512345678")
	 */
	public static String normalizeWhatsAppPhone(String rawPhone)
	{
		if (rawPhone == null || rawPhone.isBlank())
		{
			return rawPhone;
		}

		String digits = rawPhone.replaceAll("\\D", "");

		// Mexico (+52): strip the extra '1' after '52'
		if (digits.startsWith("521") && digits.length() == 13)
		{
			return "52" + digits.substring(3);
		}

		// Argentina (+54): strip the extra '9' after '54'
		if (digits.startsWith("549") && digits.length() == 13)
		{
			return "54" + digits.substring(3);
		}

		// Brazil (+55): insert the 9th digit for legacy 12-digit mobile numbers (subscriber digits 6-9)
		if (digits.startsWith("55") && digits.length() == 12 && digits.charAt(4) >= '6' && digits.charAt(4) <= '9')
		{
			return "55" + digits.substring(2, 4) + "9" + digits.substring(4);
		}

		return digits;
	}

	@Override
	public void onBroadcast(Data channel, Map message)
	{

		if (!"whatsappchat".equals(channel.get("channeltype")))
		{
			return;
		}

		if (message.get("messagetype").equals("system"))
		{
			return;
		}

		if (message.get("command") != null)
		{
			return; // a live patch of a message still being written; WhatsApp gets the finished one
		}

		String userid = channel.get("user");
		User user = getMediaArchive().getUser(userid);
		String phoneNumber = user.get("phonenumber");
		if (phoneNumber != null)
		{
			log.info("[chat] 8 sending reply " + message.get("messageid") + " to WhatsApp");
			log.info("Broadcasting message to channel " + channel.getId() + " with phone number " + phoneNumber);
			sendMessage(phoneNumber, getMessageParser().parse((String) message.get("message")));
		}

	}

	/**
	 * Marks a received message as read and shows "typing..." to its sender. WhatsApp hides it when the reply
	 * arrives, or after 25 seconds. The reply does not depend on it, so a failure is only logged.
	 */
	protected void sendTypingIndicator(String inMessageId)
	{
		CloseableHttpResponse resp = null;
		try
		{
			resp = getConnection().sharedPostWithJson(getServerRoot() + "/" + getPhoneNumberId() + "/messages", WhatsAppResponse.buildTypingIndicator(inMessageId));
			int status = resp.getStatusLine().getStatusCode();
			if (status == 200)
			{
				log.info("[chat] typing indicator shown for " + inMessageId);
			}
			else
			{
				log.warn("[chat] typing indicator failed for " + inMessageId + ", status " + status + ": " + EntityUtils.toString(resp.getEntity()));
			}
		}
		catch (Exception e)
		{
			log.warn("[chat] typing indicator failed for " + inMessageId, e);
		}
		finally
		{
			getConnection().release(resp);
		}
	}

	public void sendMessage(String toPhoneNumber, String messageText)
	{
		JSONObject replyBody = WhatsAppResponse.buildTextReply(toPhoneNumber, messageText);

		String url = getServerRoot() + "/" + getPhoneNumberId() + "/messages";

		CloseableHttpResponse resp = null;

		try
		{
			resp = getConnection().sharedPostWithJson(url, replyBody);

			int statusCode = resp.getStatusLine().getStatusCode();
			if (statusCode != 200)
			{
				log.info("Sendending: " + replyBody);
				log.info("Sendint to: " + url);
				log.error("WhatsApp send failed, status " + statusCode + " " + resp.getStatusLine().getReasonPhrase());
				log.error(EntityUtils.toString(resp.getEntity()));
				return;
			}

			log.info("Reply sent successfully to " + toPhoneNumber + ".");
			log.info("[chat] 9 WhatsApp accepted the reply: " + EntityUtils.toString(resp.getEntity()));
		}
		catch (Exception e)
		{
			log.error("Failed to send reply", e);
		}
		finally
		{
			getConnection().release(resp);
		}
	}

	protected synchronized HttpSharedConnection getConnection()
	{
		// The token can be replaced on the aiserver record while the server runs
		String token = getAccessToken();
		if (fieldConnection == null || !Objects.equals(token, fieldConnectionToken))
		{
			HttpSharedConnection connection = new HttpSharedConnection();
			connection.addSharedHeader("Authorization", "Bearer " + token);
			fieldConnection = connection;
			fieldConnectionToken = token;
		}
		return fieldConnection;
	}
}
