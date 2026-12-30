package org.entermediadb.ai.assistant;

import java.util.Collection;
import java.util.Iterator;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.ai.AgentContext;
import org.entermediadb.ai.ChatMessageContext;
import org.entermediadb.ai.agentjobs.AgentJob;
import org.entermediadb.ai.agentjobs.AgentJobManager;
import org.entermediadb.ai.informatics.InformaticsProcessorManager;
import org.entermediadb.ai.skills.MediaCreationSkill;
import org.entermediadb.ai.skills.QuestionsConfirmSkill;
import org.entermediadb.ai.skills.SearchingSemanticSkill;
import org.entermediadb.ai.skills.SearchingTablesSkill;
import org.entermediadb.ai.skills.SearchingViewRelatedSkill;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.modules.BaseMediaModule;
import org.entermediadb.scripts.ScriptLogger;
import org.entermediadb.websocket.chat.ChatServer;
import org.entermediadb.workspace.WorkspaceManager;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.WebPageRequest;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;
import org.openedit.util.JSONParser;

public class AgentModule extends BaseMediaModule
{
	private static final Log log = LogFactory.getLog(AgentModule.class);

	public AssistantManager getAssistantManager(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		AssistantManager assistantManager = (AssistantManager) getMediaArchive(catalogid).getBean("assistantManager");
		return assistantManager;
	}

	public MediaCreationSkill getCreationSkill(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		MediaCreationSkill creationManager = (MediaCreationSkill) getMediaArchive(catalogid).getBean("creationSkill");
		return creationManager;
	}

	public QuestionsConfirmSkill getQuestionsSkill(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		QuestionsConfirmSkill questionsManager = (QuestionsConfirmSkill) getMediaArchive(catalogid).getBean("questionsConfirmSkill");
		return questionsManager;
	}

	public SearchingTablesSkill getSearchingTablesSkill(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		SearchingTablesSkill searchingManager = (SearchingTablesSkill) getMediaArchive(catalogid).getBean("searchingTablesSkill");
		return searchingManager;
	}

	public SearchingSemanticSkill getSearchingSemanticSkill(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		SearchingSemanticSkill searchingManager = (SearchingSemanticSkill) getMediaArchive(catalogid).getBean("searchingSemanticSkill");
		return searchingManager;
	}

	public SearchingViewRelatedSkill getSearchingViewRelatedSkill(WebPageRequest inReq)
	{
		String catalogid = inReq.findValue("catalogid");
		SearchingViewRelatedSkill searchingManager = (SearchingViewRelatedSkill) getMediaArchive(catalogid).getBean("searchingViewRelatedSkill");
		return searchingManager;
	}

	public void searchTables(WebPageRequest inReq) throws Exception
	{
		AgentContext agentContext = (AgentContext) inReq.getPageValue("agentcontext");

		getSearchingTablesSkill(inReq).searchTables(inReq, agentContext.getAiSearchParams());
	}

	public void chatAgentSemanticSearch(WebPageRequest inReq) throws Exception
	{
		AgentContext agentContext = (AgentContext) inReq.getPageValue("agentcontext");

		String semanticquery = agentContext.get("semanticquery");

		agentContext.setValue("semanticquery", null);
		// agentContext.setRunFunctionName(null);

		inReq.setRequestParameter("semanticquery", semanticquery);
		if (agentContext.getExcludedEntityIds() != null)
		{
			String[] excluded = agentContext.getExcludedEntityIds().toArray(new String[0]);
			inReq.setRequestParameter("excludeentityids", excluded);
		}
		if (agentContext.getExcludedAssetIds() != null)
		{
			String[] excluded = agentContext.getExcludedAssetIds().toArray(new String[0]);
			inReq.setRequestParameter("excludeassetids", excluded);
		}

		if (semanticquery == null)
		{
			return;
		}

		String query = (String) semanticquery;

		if (query != null && !"null".equals(query))
		{
			getSearchingSemanticSkill(inReq).semanticSearch(inReq);
		}
	}

	// public void mcpSearch(WebPageRequest inReq) throws Exception
	// {
	// getAssistantManager(inReq).regularSearch(inReq, true);
	// }

	public void loadSemanticMatches(WebPageRequest inReq) throws Exception
	{
		String query = inReq.getRequestParameter("semanticquery");

		if (query != null && !"null".equals(query))
		{
			getSearchingSemanticSkill(inReq).semanticSearch(inReq);
		}
	}

	public void recreateFunctions(WebPageRequest inReq) throws Exception
	{
		ScriptLogger log = (ScriptLogger) inReq.getPageValue("log");
		AssistantManager assistant = (AssistantManager) getMediaArchive(inReq).getBean("assistantManager");
		assistant.addSmartCreatorTypes(log);

		SearchingTablesSkill searchingManager = getSearchingTablesSkill(inReq);
		searchingManager.createPossibleFunctionParameters(log);

		// Add AI functions to mediadb
		WorkspaceManager workspaceManager = (WorkspaceManager) getMediaArchive(inReq).getBean("workspaceManager");
		workspaceManager.createMediaDbAiFunctionEndPoints(getMediaArchive(inReq).getCatalogId());

	}

	public void loadModuleSchemaForJson(WebPageRequest inReq) throws Exception
	{
		AssistantManager assistant = (AssistantManager) getMediaArchive(inReq).getBean("assistantManager");
		Collection<String> modulesenum = assistant.getModulesAsEnum();
		inReq.putPageValue("modulesenum", modulesenum);
	}

	public void loadSearchSuggestions(WebPageRequest inReq) throws Exception
	{
		SearchingTablesSkill searching = (SearchingTablesSkill) getMediaArchive(inReq).getBean("searchingTablesSkill");
		Collection<String> suggestions = searching.makeSearchSuggestions(inReq.getUserProfile());
		inReq.putPageValue("suggestions", suggestions);
	}

	public void saveAgentContextField(WebPageRequest inReq) throws Exception
	{
		AgentContext agentContext = (AgentContext) inReq.getPageValue("agentcontext");
		String fieldname = inReq.getRequestParameter("fieldname");
		String fieldvalue = inReq.getRequestParameter("fieldvalue");
		agentContext.setValue(fieldname, fieldvalue);
		Searcher searcher = getMediaArchive(inReq).getSearcher("agentcontext");
		searcher.saveData(agentContext, inReq.getUser());
	}

	public void loadTutorials(WebPageRequest inReq) throws Exception
	{
		Searcher tutorialsearcher = getMediaArchive(inReq).getSearcher("entitytutorial");
		HitTracker hits = tutorialsearcher.query().exact("featured", true).search();

		inReq.putPageValue("tutorials", hits);
	}

	public void sendWelcomeIfNeeded(WebPageRequest inReq) throws Exception
	{
		MediaArchive mediaArchive = getMediaArchive(inReq);

		AssistantManager assistantManager = (AssistantManager) mediaArchive.getBean("assistantManager");

		// Get the contenxt and update it first
		String channelid = inReq.getRequestParameter("channel");
		if (channelid == null)
		{
			// log.error("Channel is required to send welcome message");
			return;
		}
		Data channel = mediaArchive.getCachedData("channel", channelid);
		String applicationid = inReq.findValue("applicationid");
		ChatMessageContext chatAgentContext = assistantManager.loadChatContext(applicationid, channel);
		if (chatAgentContext == null)
		{
			// log.error("Chat context is required to send welcome message");
			return;
		}
		chatAgentContext.setLocale(inReq.getLocale());
		// Refresh drop down area?
		inReq.putPageValue("agentcontext", chatAgentContext);

		boolean firesystemmessage = false;
		String systemmessage = null;

		String functionname = inReq.getRequestParameter("functionname");

		String currentscenarioid = inReq.getRequestParameter("currentscenario");
		if (currentscenarioid == null)
		{
			if (chatAgentContext.getCurrentAgentJob() != null)
			{
				currentscenarioid = chatAgentContext.getCurrentAgentJob().getScenarioId();
			}
			else
			{
				currentscenarioid = inReq.findValue("defaultscenarioid");
				if (currentscenarioid == null)
				{
					currentscenarioid = defaultScenarioFor(channel);
				}
			}
		}

		// See if change of scenario
		if (chatAgentContext.getCurrentAgentJob() != null && !currentscenarioid.equals(chatAgentContext.getCurrentAgentJob().getScenarioId()))
		{
			chatAgentContext.setCurrentAgentJob(null);
		}
		if (chatAgentContext.getCurrentAgentJob() == null)
		{
			// Scenario changed. Copy the scenario into a new agentjob and start over.
			AgentJobManager agentJobManager = (AgentJobManager) mediaArchive.getBean("agentJobManager");
			AgentJob job = agentJobManager.importScenario(currentscenarioid, chatAgentContext);
			chatAgentContext.setCurrentAgentJob(job);
			mediaArchive.saveData("agentcontext", chatAgentContext);

			//String functionpath = chatAgentContext.getCurrentAgentJob().getScenarioId() + "." + chatAgentContext.getCurrentAgentJobStep().getEnabledId();
			//chatAgentContext.getChannel().setValue("startup_scenario", functionpath);
			//mediaArchive.saveData("channel", chatAgentContext.getChannel());

			chatAgentContext.put("currentscenario", chatAgentContext.getCurrentAgentJob().getScenarioId());

			firesystemmessage = true;
			// Set in the page's xconf; sent to the agent when a chat starts, never shown in the chat
			systemmessage = inReq.getPage().get("greetingmessage");

			if (functionname == null)
			{
				functionname = chatAgentContext.getCurrentAgentJob().getScenarioId() + "_welcome";
			}
		}
		else if (functionname != null)
		{
			firesystemmessage = true;
		}

		if (!firesystemmessage)
		{

			return;
		}

		MultiValued agentMessage = chatAgentContext.getAgentMessage();
		if (agentMessage == null)
		{
			agentMessage = (MultiValued) mediaArchive.getSearcher("chatterbox").createNewData();
			chatAgentContext.setAgentMessage(agentMessage);
		}

		Collection<String> params = inReq.getParameterMap().keySet();
		// boolean context
		for (Iterator iterator = params.iterator(); iterator.hasNext();)
		{
			String key = (String) iterator.next();
			if (key.startsWith("context_"))
			{
				String value = inReq.getRequestParameter(key);
				if (value != null)
				{
					String keyName = key.substring("context_".length());
					chatAgentContext.putContextValue(keyName, value);
				}
			}
		}

		saveSubmittedForm(inReq, mediaArchive, channelid, functionname);

		mediaArchive.saveData("agentcontext", chatAgentContext);
		inReq.putPageValue("currentfunction", functionname);
		// assistantManager.sendSystemMessage(chatAgentContext, inReq.getUserName(), functionname);
		assistantManager.sendSystemMessage(chatAgentContext, inReq.getUserName(), systemmessage, functionname);
	}

	/**
	 * A form the agent sent in the chat (a message whose JSON has a "form" list) is posted back here by its submit
	 * button. Standard parameters: {@code formmessageid} is the id of the form message (the apps send it); without it
	 * the newest unsubmitted form of the channel that runs the posted {@code functionname} is used. The posted values
	 * are written into the message's form fields (each field's "value", matched by field name) and the message gets
	 * {@code "submitted": true}, then it is saved and sent to the clients again, so every client shows what was
	 * submitted instead of an empty form. Nothing happens when the post is not a form submission.
	 */
	protected void saveSubmittedForm(WebPageRequest inReq, MediaArchive inArchive, String inChannelId, String inFunctionName)
	{
		String messageid = inReq.getRequestParameter("formmessageid");
		if (messageid == null && inFunctionName == null)
		{
			return;
		}
		try
		{
			MultiValued formmessage = null;
			if (messageid != null)
			{
				formmessage = (MultiValued) inArchive.getData("chatterbox", messageid);
				if (formmessage != null && !inChannelId.equals(formmessage.get("channel")))
				{
					log.error("Form message " + messageid + " is not in channel " + inChannelId);
					return;
				}
			}
			else
			{
				Collection<MultiValued> recent = inArchive.query("chatterbox").exact("channel", inChannelId).sort("dateDown").hitsPerPage(20).search();
				for (MultiValued candidate : recent)
				{
					JSONObject json = parseFormMessage(candidate);
					if (json != null && !Boolean.TRUE.equals(json.get("submitted")) && inFunctionName.equals(hiddenValue(json, "functionname")))
					{
						formmessage = candidate;
						break;
					}
				}
			}
			if (formmessage == null)
			{
				return;
			}
			JSONObject json = parseFormMessage(formmessage);
			if (json == null || Boolean.TRUE.equals(json.get("submitted")))
			{
				return; // Not a form, or already submitted
			}
			for (Object field : (JSONArray) json.get("form"))
			{
				JSONObject fieldjson = (JSONObject) field;
				String name = (String) fieldjson.get("name");
				String value = name == null ? null : inReq.getRequestParameter(name);
				if (value != null)
				{
					fieldjson.put("value", value);
				}
			}
			json.put("submitted", Boolean.TRUE);
			formmessage.setValue("message", json.toJSONString());
			inArchive.saveData("chatterbox", formmessage);
			ChatServer server = (ChatServer) inArchive.getBean("chatServer");
			server.broadcastMessage(inArchive.getCatalogId(), formmessage);
		}
		catch (Exception ex)
		{
			log.error("Could not save the submitted form in channel " + inChannelId, ex);
		}
	}

	/** The message's JSON when it has a form, otherwise null */
	protected JSONObject parseFormMessage(Data inMessage) throws Exception
	{
		String text = inMessage.get("message");
		if (text == null || !text.trim().startsWith("{") || !text.contains("\"form\""))
		{
			return null;
		}
		Object parsed = new JSONParser().parse(text);
		if (parsed instanceof JSONObject && ((JSONObject) parsed).get("form") instanceof JSONArray)
		{
			return (JSONObject) parsed;
		}
		return null;
	}

	protected String hiddenValue(JSONObject inForm, String inName)
	{
		for (Object field : (JSONArray) inForm.get("form"))
		{
			JSONObject fieldjson = (JSONObject) field;
			if (inName.equals(fieldjson.get("name")))
			{
				Object value = fieldjson.get("value");
				return value == null ? null : value.toString();
			}
		}
		return null;
	}

	/**
	 * Team chats start with the quiet monitor. Entity and EME chats start with their welcome menu.
	 */
	protected String defaultScenarioFor(Data inChannel)
	{
		String channeltype = inChannel == null ? null : inChannel.get("channeltype");
		if ("emeteamchat".equals(channeltype))
		{
			return "team_chat_monitor";
		}
		if ("agententitychat".equals(channeltype))
		{
			return "entity_chat_welcome_menu";
		}
		return "eme_server_welcome_menu";
	}

	public AgentContext loadAgentContext(WebPageRequest inReq) throws Exception
	{
		AssistantManager assistantManager = (AssistantManager) getMediaArchive(inReq).getBean("assistantManager");

		// Get the contenxt and update it first
		Data currentchannel = (Data) inReq.getPageValue("currentchannel");
		if (currentchannel == null)
		{
			throw new Exception("Channel is required to load context");
		}

		String applicationid = inReq.findValue("applicationid");

		if (inReq.getPageValue("agentcontext") != null)
		{
			return (AgentContext) inReq.getPageValue("agentcontext");
		}
		AgentContext context = assistantManager.loadChatContext(applicationid, currentchannel);

		context.setLocale(inReq.getLocale());

		inReq.putPageValue("agentcontext", context);

		inReq.setRequestParameter("channel", currentchannel.getId());
		// if( toplevel != null )
		// {
		// context.setTopLevelFunctionName(toplevel);
		// }
		// String functionname = inReq.getRequestParameter("functionname");
		// if( functionname != null )
		// {
		// context.setFunctionName(functionname);
		// }
		// if( toplevel != null ||functionname != null )
		// {
		// getMediaArchive(inReq).saveData("agentcontext",context);
		// }
		return context;

		// Now that Context is set. Let the chat respond
		// Refresh drop down area?
	}

	public void monitorChannels(WebPageRequest inReq) throws Exception
	{
		MediaArchive archive = getMediaArchive(inReq);
		AssistantManager assistantManager = (AssistantManager) archive.getBean("assistantManager");
		ScriptLogger log = (ScriptLogger) inReq.getPageValue("log");
		assistantManager.monitorChannels(log);
	}

	public void verifyRevisions(WebPageRequest inReq)
	{
		Data data = (Data) inReq.getPageValue("data");

	}

	public void monitorAiServers(WebPageRequest inReq) throws Exception
	{
		MediaArchive archive = getMediaArchive(inReq);
		AssistantManager assistantManager = (AssistantManager) archive.getBean("assistantManager");
		ScriptLogger log = (ScriptLogger) inReq.getPageValue("log");
		assistantManager.monitorAiServers(log);
	}

	public void resetInformatics(WebPageRequest inReq) throws Exception
	{
		MediaArchive archive = getMediaArchive(inReq);
		InformaticsProcessorManager manager = (InformaticsProcessorManager) archive.getBean("informaticsProcessorManager");
		ScriptLogger log = (ScriptLogger) inReq.getPageValue("log");

		String moduleid = inReq.findValue("module");

		String hitsessionid = inReq.getRequestParameter("hitssessionid");
		HitTracker hitsession = (HitTracker) inReq.getSessionValue(hitsessionid);
		manager.resetInformatics(moduleid, hitsession.getSelectedHitracker());

	}

	public void loadRelatedRecords(WebPageRequest inReq) throws Exception
	{
		String entityid = inReq.findValue("entityid");
		String entitymoduleid = inReq.findValue("entitymoduleid");

		Collection<Map> related = getSearchingViewRelatedSkill(inReq).getRelatedRecords(entitymoduleid, entityid);

		inReq.putPageValue("relatedrecords", related);
	}

	public void loadRelatedRecordList(WebPageRequest inReq) throws Exception
	{
		String entityid = inReq.findValue("entityid");
		String entitymoduleid = inReq.findValue("entitymoduleid");
		String listid = inReq.getRequestParameter("relatedmoduleid");

		Data recordmodule = getMediaArchive(inReq).getCachedData("module", listid);
		inReq.putPageValue("recordmodule", recordmodule);

		Collection<Data> recordlist = getSearchingViewRelatedSkill(inReq).getRelatedRecordList(entitymoduleid, entityid, listid);

		inReq.putPageValue("recordlist", recordlist);
	}

	public void loadRecord(WebPageRequest inReq) throws Exception
	{
		String entityid = inReq.findValue("entityid");
		String entitymoduleid = inReq.findValue("entitymoduleid");
		String listid = inReq.getRequestParameter("relatedmoduleid");
		String recordid = inReq.getRequestParameter("recordid");

		Data recordmodule = getMediaArchive(inReq).getCachedData("module", listid);
		inReq.putPageValue("recordmodule", recordmodule);

		Data record = getSearchingViewRelatedSkill(inReq).getRecord(entitymoduleid, entityid, listid, recordid);

		inReq.putPageValue("record", record);
	}

	// public void startInformatics(WebPageRequest inReq) throws Exception
	// {
	// MediaArchive archive = getMediaArchive(inReq);
	// InformaticsProcessorAgent informaticsManager =
	// (InformaticsProcessorAgent)archive.getBean("informaticsSkill");
	// ScriptLogger logger = (ScriptLogger)inReq.getPageValue("log");
	// informaticsManager.processAll(logger);
	// }
}
