package org.entermediadb.tasks;

import java.io.BufferedReader;
import java.io.StringReader;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.websocket.chat.ChatServer;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.openedit.CatalogEnabled;
import org.openedit.Data;
import org.openedit.ModuleManager;
import org.openedit.MultiValued;
import org.openedit.OpenEditException;
import org.openedit.WebPageRequest;
import org.openedit.data.QueryBuilder;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;
import org.openedit.users.Group;
import org.openedit.users.User;
import org.openedit.util.DateStorageUtil;

public class GoalManager implements CatalogEnabled
{
	private static final Log log = LogFactory.getLog(GoalManager.class);

	public static final String TASK_REQUESTED = "0";
	public static final String TASK_COMPLETED = "3";
	public static final String TASK_ON_AGENDA = "6";

	private static final Collection<String> DONE = Arrays.asList("completed", "closed");

	protected ModuleManager fieldModuleManager;

	public GoalManager() {
		// TODO Auto-generated constructor stub
	}

	protected ModuleManager getModuleManager()
	{
		return fieldModuleManager;
	}

	public void setModuleManager(ModuleManager inModuleManager)
	{
		fieldModuleManager = inModuleManager;
	}

	protected String getCatalogId()
	{
		return fieldCatalogId;
	}

	public void setCatalogId(String inCatalogId)
	{
		fieldCatalogId = inCatalogId;
	}

	protected String fieldCatalogId;

	protected MediaArchive getMediaArchive()
	{
		MediaArchive archive = (MediaArchive) getModuleManager().getBean(getCatalogId(), "mediaArchive");
		return archive;
	}

	public Data addAction(String inOwner, String taskid, String collectiverole, String roleuserid)
	{
		MediaArchive archive = getMediaArchive();
		Data task = (Data) archive.getData("goaltask", taskid);

		Searcher searcher = archive.getSearcher("goaltaskuserrole");

		Data newpoints = (MultiValued) searcher.createNewData();
		// Set theuser based on the team?
		newpoints.setValue("roleuserid", roleuserid);
		newpoints.setValue("collectiverole", collectiverole);
		newpoints.setValue("goaltaskid", taskid);

		newpoints.setValue("owner", inOwner);
		newpoints.setValue("date", new Date());
		newpoints.setValue("actioncount", 1);
		searcher.saveData(newpoints);

		Map role = findRole(task, collectiverole, roleuserid);
		Collection existing = searcher.query().exact("roleuserid", roleuserid).exact("collectiverole", collectiverole).exact("goaltaskid", taskid).search();
		role.put("actioncount", existing.size());
		archive.saveData("goaltask", task);
		return task;
	}

	public Data removeAction(String inActionId)
	{
		MediaArchive archive = getMediaArchive();

		Searcher searcher = archive.getSearcher("goaltaskuserrole");

		Data oneaction = (Data) searcher.searchById(inActionId);
		if (oneaction != null)
		{
			searcher.delete(oneaction, null);
			Data task = (Data) archive.getData("goaltask", oneaction.get("goaltaskid"));
			String roleuserid = oneaction.get("roleuserid");
			String collectiverole = oneaction.get("collectiverole");
			Collection existingroleactions = searcher.query().exact("roleuserid", roleuserid).exact("collectiverole", collectiverole).exact("goaltaskid", task.getId()).search();
			Map role = findRole(task, collectiverole, roleuserid);
			role.put("actioncount", existingroleactions.size());
			archive.saveData("goaltask", task);
			return task;
		}
		return null;
	}

	public Map findRole(String inTaskId, String collectiverole, String roleuserid)
	{
		Data task = (Data) getMediaArchive().getCachedData("goaltask", inTaskId);
		if (task == null)
		{
			return null;
		}
		Collection roles = (Collection) task.getValue("taskroles");
		Map role = findRole(roles, collectiverole, roleuserid);
		return role;
	}

	public Map findRole(Data inTask, String collectiverole, String roleuserid)
	{
		if (inTask == null)
		{
			return null;
		}
		Collection roles = (Collection) inTask.getValue("taskroles");
		Map role = findRole(roles, collectiverole, roleuserid);
		return role;
	}

	protected Map findRole(Collection<Map> inRows, String inCollectiverole, String inroleuserid)
	{
		if (inRows == null || inRows.isEmpty())
		{
			return null;
		}
		if (inroleuserid != null)
		{
			for (Map row : inRows)
			{
				String roleid = (String) row.get("collectiverole");
				if (inCollectiverole.equals(roleid))
				{
					String roleuserid = (String) row.get("roleuserid");
					if (roleuserid != null && roleuserid.equals(inroleuserid))
					{
						return row;
					}
				}
			}
		}
		for (Map row : inRows)
		{
			String roleid = (String) row.get("collectiverole");
			if (inCollectiverole.equals(roleid))
			{
				String roleuserid = (String) row.get("roleuserid");
				if (inroleuserid != null && roleuserid == null)
				{
					return row;
				}
			}
		}
		// Now be less picky
		for (Map row : inRows)
		{
			String roleid = (String) row.get("collectiverole");
			if (inCollectiverole.equals(roleid))
			{
				String roleuserid = (String) row.get("roleuserid");
				if (roleuserid == null)
				{
					return row;
				}
			}
		}
		// Super not picky
		if (inroleuserid == null)
		{
			Map foundone = null;
			int count = 0;
			for (Map row : inRows)
			{
				String roleid = (String) row.get("collectiverole");
				if (inCollectiverole.equals(roleid))
				{
					foundone = row;
					count++;
				}
			}
			if (count == 1) // If only one then send it
			{
				return foundone;
			}
		}
		return null;
	}

	public Collection listActions(String inTaskId, String inRoleId, String roleuserid)
	{
		if (roleuserid == null)
		{
			return Collections.EMPTY_LIST;
		}

		Searcher searcher = getMediaArchive().getSearcher("goaltaskuserrole");

		Collection points = searcher.query().exact("roleuserid", roleuserid).exact("collectiverole", inRoleId).exact("goaltaskid", inTaskId).sort("date").search();

		Data task = (Data) getMediaArchive().getCachedData("goaltask", inTaskId);

		Map role = findRole(task, inRoleId, roleuserid);
		if (role != null)
		{
			Object roleactioncount = role.get("actioncount");
			if (roleactioncount == null || points.size() != Integer.parseInt(roleactioncount.toString()))
			{
				role.put("actioncount", points.size());
				getMediaArchive().saveData("goaltask", task);
			}

		}

		return points;

	}

	public void addStatus(MediaArchive archive, MultiValued selectedgoal, String editedby)
	{

		Collection userids = new HashSet();
		Collection likes = selectedgoal.getValues("userlikes");
		if (likes != null)
		{
			userids.addAll(likes);
		}
		String owner = selectedgoal.get("owner");
		if (owner != null)
		{
			userids.add(owner);
		}

		String collectionid = selectedgoal.get("collectionid");
		// Find all the users
		Collection team = archive.query("librarycollectionusers").exact("collectionid", collectionid).exact("ontheteam", "true").search();

		for (Iterator iterator = team.iterator(); iterator.hasNext();)
		{
			Data follower = (Data) iterator.next();
			String userid = follower.get("followeruser");
			if (userid != null)
			{
				userids.add(userid);
			}
		}

		Group agents = archive.getGroup("agents");
		if (agents != null)
		{
			Collection users = archive.getUserManager().getUsersInGroup(agents);
			for (Iterator iterator = users.iterator(); iterator.hasNext();)
			{
				Data auser = (Data) iterator.next();
				userids.add(auser.getId());
			}
		}

		Collection tosave = new ArrayList();

		for (Iterator iterator = userids.iterator(); iterator.hasNext();)
		{
			String userid = (String) iterator.next();
			MultiValued status = (MultiValued) archive.query("statuschanges").exact("goalid", selectedgoal.getId()).exact("userid", userid).searchOne();

			String existingstatus = (String) selectedgoal.get("projectstatus");
			if (status == null)
			{
				status = (MultiValued) archive.getSearcher("statuschanges").createNewData();
				status.setValue("goalid", selectedgoal.getId());
				status.setValue("userid", userid);
				status.setValue("previousstatus", existingstatus);
			}
			else
			{
				// String previous = status.get("previousstatus");
				// if( !existingstatus.equals(previous))
				// {
				// status.setValue("previousstatus",existingstatus);
				status.setValue("notified", false);
				// }
			}
			status.setValue("collectionid", collectionid);
			status.setValue("date", new Date());
			status.setValue("editedbyid", editedby);

			tosave.add(status);
		}
		archive.saveData("statuschanges", tosave);
	}

	public Data createGoal(String inUser, Data message, String inCollectionid)
	{
		MediaArchive archive = getMediaArchive();

		String content = message.get("message");

		Searcher searcher = archive.getSearcher("projectgoal");
		MultiValued goal = (MultiValued) searcher.query().exact("chatparentid", message.getId()).searchOne();
		if (goal == null)
		{
			goal = (MultiValued) searcher.createNewData();
			goal.setValue("tickettype", "chat");
			goal.setValue("ticketlevel", "2");
			goal.setValue("projectstatus", "open");
			goal.setValue("creationdate", new Date());
			goal.setValue("collectionid", inCollectionid);
			goal.setValue("chatparentid", message.getId());
			goal.addValue("userlikes", inUser);
			goal.setValue("owner", inUser);
			// goal.setValue("details",content);
			try
			{
				String firstline = new BufferedReader(new StringReader(content)).readLine();
				goal.setName(firstline);
			}
			catch (Exception ex)
			{
				// ignore
			}
			searcher.saveData(goal);
			addStatus(archive, goal, inUser);

		}

		return goal;
	}

	public void createTask(MultiValued inGoal, Data inMessage, String inUser, String intaskstatus)
	{
		Searcher tasksearcher = (Searcher) getMediaArchive().getSearcher("goaltask");

		String content = inMessage.get("message");

		// String ashtml = XmlUtil.safeHtml(content);

		Data task = tasksearcher.createNewData();

		task.setValue("projectgoal", inGoal.getId());
		String collectionid = inGoal.get("collectionid");
		task.setValue("collectionid", collectionid);
		// task.setValue("projectdepartment",categoryid);
		task.setValue("completedby", inUser);
		task.setValue("taskstatus", intaskstatus); // On Agenda
		// task.setValue("projectdepartmentparents",cat.getParentCategories());

		task.setValue("creationdate", new Date());
		// TODO add Ordering and add when pyshing agendas
		task.setValue("comment", content);
		// task.setName(tasks[i]);
		tasksearcher.saveData(task);

	}

	public void createTask(MultiValued inGoal, Data inMessage, String intaskstatus)
	{
		String userid = inMessage.get("user");
		createTask(inGoal, inMessage, userid, intaskstatus);
	}

	public void createTasks(MultiValued inGoal, Data inMessage, String intaskstatus)
	{
		Searcher tasksearcher = (Searcher) getMediaArchive().getSearcher("goaltask");

		String content = inMessage.get("message");

		// Split on numbers
		String[] tasks = content.split("[\\r\\n]+"); // , /gm);
		// "[{}]"
		Collection tosave = new ArrayList();

		long now = System.currentTimeMillis();

		if (intaskstatus == null)
		{
			intaskstatus = "0;"; // 6
		}
		int start = 0;
		if (tasks.length > 1)
		{
			start = 1;
		}

		for (int i = start; i < tasks.length; i++)
		{
			// TODO: Check for items with numbers?
			// Spit out everything else back to chat?

			Data task = tasksearcher.createNewData();
			String userid = inMessage.get("user");
			task.setValue("projectgoal", inGoal.getId());
			String collectionid = inGoal.get("collectionid");
			task.setValue("collectionid", collectionid);
			// task.setValue("projectdepartment",categoryid);
			task.setValue("completedby", userid);
			task.setValue("taskstatus", intaskstatus); // On Agenda
			// task.setValue("projectdepartmentparents",cat.getParentCategories());

			task.setValue("creationdate", new Date(now + i));
			// TODO add Ordering and add when pyshing agendas
			task.setValue("comment", tasks[i]);
			// task.setName(tasks[i]);
			tosave.add(task);

		}
		tasksearcher.saveAllData(tosave, null);

	}

	public Map saveRole(String inTaskid, String inCollectiverole, String inRoleuserid, String notes)
	{
		MediaArchive archive = getMediaArchive();
		Data task = (Data) archive.getData("goaltask", inTaskid);

		Map role = findRole(task, inCollectiverole, inRoleuserid);
		if (role == null)
		{
			role = findRole(task, inCollectiverole, null);
		}
		if (role == null)
		{
			throw new OpenEditException("No such role");
		}
		role.put("name", notes);
		role.put("roleuserid", inRoleuserid);

		archive.saveData("goaltask", task);
		return role;
	}

	public void removeRole(String inTaskid, String inCollectiverole, String inRoleuserid)
	{
		MediaArchive archive = getMediaArchive();
		Data task = (Data) archive.getData("goaltask", inTaskid);

		Collection roles = (Collection) task.getValue("taskroles");

		Map role = findRole(task, inCollectiverole, inRoleuserid);
		if (role == null)
		{
			role = findRole(task, inCollectiverole, null);
		}
		if (role == null)
		{
			throw new OpenEditException("No such role");
		}
		// TODO: Delete all the actions
		roles.remove(role);
		archive.saveData("goaltask", task);
	}

	/** Goals of a project that are still open, or the ones that are done. */
	public HitTracker listGoals(String inCollectionId, boolean inDone)
	{
		QueryBuilder query = getMediaArchive().query("projectgoal").exact("collectionid", inCollectionId);
		if (inDone)
		{
			query.orgroup("projectstatus", DONE);
		}
		else
		{
			for (String status : DONE)
			{
				query.not("projectstatus", status);
			}
		}
		return query.sort("ticketlevelDown").sort("creationdateDown").search();
	}

	public boolean isDone(Data inGoal)
	{
		return DONE.contains(inGoal.get("projectstatus"));
	}

	/** The due date as yyyy-MM-dd. The other dates in the JSON are in UTC, where it can be another day. */
	public String getDueDay(Data inGoal)
	{
		Date due = DateStorageUtil.getStorageUtil().parseFromObject(inGoal.getValue("deliverydate"));
		return due == null ? null : new Date(due.getTime()).toInstant().atZone(ZoneId.systemDefault()).toLocalDate().toString();
	}

	/**
	 * Makes a goal of a chat message: the first line is its name and every following line a task. On the
	 * Agenda a single line is a task too. A message that is a goal already stays as it is.
	 */
	public MultiValued createGoalFromMessage(String inUser, Data inMessage, String inCollectionId, boolean inAgenda)
	{
		MediaArchive archive = getMediaArchive();
		MultiValued existing = (MultiValued) archive.query("projectgoal").exact("chatparentid", inMessage.getId()).searchOne();
		if (existing != null)
		{
			return existing;
		}
		String text = getPlainText(inMessage.get("message"));
		if (text.isEmpty())
		{
			text = getPlainText(inMessage.get("messageplain"));
		}
		if (text.isEmpty())
		{
			throw new OpenEditException("This message has no text to make a goal of");
		}
		Data plain = archive.getSearcher("chatterbox").createNewData();
		plain.setId(inMessage.getId());
		plain.setValue("user", inMessage.get("user"));
		plain.setValue("message", text);

		MultiValued goal = (MultiValued) createGoal(inUser, plain, inCollectionId);
		if (inAgenda)
		{
			createTasks(goal, plain, TASK_ON_AGENDA);
			goal.setValue("ticketlevel", "1");
			archive.saveData("projectgoal", goal);
		}
		else if (text.contains("\n"))
		{
			createTasks(goal, plain, TASK_REQUESTED);
		}
		return goal;
	}

	/** The text of a chat message, which can be a Quill delta, HTML or text, without empty lines. */
	protected String getPlainText(String inMessage)
	{
		if (inMessage == null)
		{
			return "";
		}
		String text = inMessage.trim();
		if (text.startsWith("{") || text.startsWith("["))
		{
			String delta = getDeltaText(text);
			text = delta == null ? text : delta;
		}
		else if (text.matches("(?s).*</?[a-zA-Z][^>]*>.*"))
		{
			Document html = Jsoup.parse(text);
			html.outputSettings(new Document.OutputSettings().prettyPrint(false));
			html.select("br").after("\n");
			html.select("p, div, li, h1, h2, h3, h4, tr").append("\n");
			text = html.wholeText();
		}
		StringBuilder lines = new StringBuilder();
		for (String line : text.split("[\\r\\n]+"))
		{
			if (!line.isBlank())
			{
				lines.append(lines.length() > 0 ? "\n" : "").append(line.strip());
			}
		}
		return lines.toString();
	}

	/** Null when it is not a Quill delta. */
	private String getDeltaText(String inJson)
	{
		Object ops;
		try
		{
			ops = new JSONParser().parse(inJson);
		}
		catch (Exception ex)
		{
			return null; // Text that starts with a bracket
		}
		if (ops instanceof JSONObject)
		{
			ops = ((JSONObject) ops).get("ops");
		}
		if (!(ops instanceof JSONArray))
		{
			return null;
		}
		StringBuilder text = new StringBuilder();
		for (Object op : (JSONArray) ops)
		{
			if (!(op instanceof JSONObject) || !((JSONObject) op).containsKey("insert"))
			{
				return null;
			}
			Object insert = ((JSONObject) op).get("insert");
			if (insert instanceof String) // else an image
			{
				text.append(insert);
			}
		}
		return text.toString();
	}

	/**
	 * Creates a goal when inGoal is null. inFields has only what changes; an empty value clears a field.
	 */
	public MultiValued saveGoal(User inUser, String inCollectionId, MultiValued inGoal, Map<String, String> inFields)
	{
		MediaArchive archive = getMediaArchive();
		MultiValued goal = inGoal;
		if (goal == null)
		{
			goal = (MultiValued) archive.getSearcher("projectgoal").createNewData();
			goal.setValue("collectionid", inCollectionId);
			goal.setValue("creationdate", new Date());
			goal.setValue("owner", inUser.getId());
			goal.addValue("userlikes", inUser.getId());
			goal.setValue("ticketlevel", "1");
			goal.setValue("projectstatus", "open");
		}
		String name = inFields.getOrDefault("name", goal.getName());
		if (name == null || name.isBlank())
		{
			throw new OpenEditException("Name is required");
		}
		goal.setName(name.strip());
		if (inFields.containsKey("details"))
		{
			goal.setValue("details", emptyToNull(inFields.get("details")));
		}
		if (inFields.containsKey("ticketlevel"))
		{
			setListValue(goal, "ticketlevel", inFields.get("ticketlevel"));
		}
		if (inFields.containsKey("projectstatus"))
		{
			boolean wasdone = isDone(goal);
			setListValue(goal, "projectstatus", inFields.get("projectstatus"));
			if (wasdone && !isDone(goal))
			{
				goal.setValue("resolveddate", null);
				goal.setValue("resolveusers", null);
			}
		}
		if (inFields.containsKey("deliverydate"))
		{
			goal.setValue("deliverydate", parseDay(inFields.get("deliverydate")));
		}
		goal.setValue("lasteditedby", inUser.getId());
		saveGoal(inUser, goal);
		return goal;
	}

	public void resolveGoal(User inUser, MultiValued inGoal)
	{
		if (inGoal.getValue("resolveddate") == null)
		{
			inGoal.setValue("resolveddate", new Date());
		}
		inGoal.setValue("resolveusers", inGoal.getValues("userlikes"));
		inGoal.setValue("projectstatus", "completed");
		inGoal.setValue("lasteditedby", inUser.getId());
		saveGoal(inUser, inGoal);
	}

	/** The saved event adds the activity of the team, as when the website saves a goal. */
	protected void saveGoal(User inUser, MultiValued inGoal)
	{
		getMediaArchive().saveData("projectgoal", inGoal);
		Map params = new HashMap();
		params.put("dataid", inGoal.getId());
		getMediaArchive().fireGeneralEvent(inUser, "projectgoal", "saved", params);
	}

	/** Deletes the goal with its tasks and their role actions, not the chat message. */
	public void deleteGoal(Data inGoal)
	{
		MediaArchive archive = getMediaArchive();
		Collection tasks = new ArrayList(archive.getProjectManager().getTasksForGoal(inGoal.getId()));
		for (Iterator iterator = tasks.iterator(); iterator.hasNext();)
		{
			deleteTask((Data) iterator.next());
		}
		archive.getSearcher("projectgoal").delete(inGoal, null);
	}

	public void deleteTask(Data inTask)
	{
		MediaArchive archive = getMediaArchive();
		Searcher actions = archive.getSearcher("goaltaskuserrole");
		Collection found = new ArrayList(actions.query().exact("goaltaskid", inTask.getId()).search());
		for (Iterator iterator = found.iterator(); iterator.hasNext();)
		{
			actions.delete((Data) iterator.next(), null);
		}
		archive.getSearcher("goaltask").delete(inTask, null);
	}

	/**
	 * Creates a task when inTask is null. inFields has only what changes. Returns whether the task was
	 * completed by this.
	 */
	public boolean saveTask(String inUser, Data inGoal, Data inTask, Map<String, String> inFields)
	{
		MediaArchive archive = getMediaArchive();
		Data task = inTask;
		if (task == null)
		{
			task = archive.getSearcher("goaltask").createNewData();
			task.setValue("projectgoal", inGoal.getId());
			task.setValue("collectionid", inGoal.get("collectionid"));
			task.setValue("creationdate", new Date());
			task.setValue("taskstatus", TASK_REQUESTED);
		}
		String comment = inFields.getOrDefault("comment", task.get("comment"));
		if (comment == null || comment.isBlank())
		{
			throw new OpenEditException("Task is required");
		}
		task.setValue("comment", comment.strip());
		if (inFields.containsKey("completedby"))
		{
			setTeamUser(task, "completedby", inFields.get("completedby"), inGoal.get("collectionid"));
		}
		boolean wascompleted = TASK_COMPLETED.equals(task.get("taskstatus"));
		if (inFields.containsKey("taskstatus"))
		{
			setListValue(task, "taskstatus", inFields.get("taskstatus"));
		}
		boolean completed = TASK_COMPLETED.equals(task.get("taskstatus"));
		if (completed && !wascompleted)
		{
			task.setValue("completedon", new Date());
			if (task.get("completedby") == null)
			{
				task.setValue("completedby", inUser);
			}
			if ("critical".equals(inGoal.get("projectstatus")))
			{
				task.setValue("completedurgent", "true");
			}
		}
		else if (wascompleted && !completed)
		{
			task.setValue("completedon", null);
			task.setValue("completedurgent", null);
		}
		if (task.getValue("startedby") == null)
		{
			task.setValue("startedby", inUser);
		}
		if (task.getValue("startedon") == null)
		{
			task.setValue("startedon", new Date());
		}
		archive.saveData("goaltask", task);
		return completed && !wascompleted;
	}

	/** The roles of a task, as copies. */
	public List<Map> getTaskRoles(Data inTask)
	{
		Object roles = inTask.getValue("taskroles");
		List<Map> copies = new ArrayList();
		if (roles instanceof Map)
		{
			copies.add(new HashMap((Map) roles));
		}
		else if (roles instanceof Collection)
		{
			for (Object role : (Collection) roles)
			{
				copies.add(new HashMap((Map) role));
			}
		}
		return copies;
	}

	private Map findExactRole(List<Map> inRoles, String inRole, String inUser)
	{
		for (Map role : inRoles)
		{
			Object user = emptyToNull((String) role.get("roleuserid"));
			if (inRole.equals(role.get("collectiverole")) && (user == null ? inUser == null : user.equals(inUser)))
			{
				return role;
			}
		}
		return null;
	}

	private Map requireRole(List<Map> inRoles, String inRole, String inUser)
	{
		Map role = inRole == null ? null : findExactRole(inRoles, inRole, emptyToNull(inUser));
		if (role == null)
		{
			throw new OpenEditException("This role is no longer on the task");
		}
		return role;
	}

	/** Without a person it goes to the one on the team who has this role. */
	public void addTaskRole(Data inTask, String inCollectionId, String inRole, String inUser, String inNote)
	{
		MediaArchive archive = getMediaArchive();
		if (inRole == null || archive.getCachedData("collectiverole", inRole) == null)
		{
			throw new OpenEditException("Role is required");
		}
		String user = emptyToNull(inUser);
		if (user == null)
		{
			Data member =
				archive.query("librarycollectionusers").exact("collectionid", inCollectionId).exact("ontheteam", "true").exact("teamroles", inRole).searchOne();
			user = member == null ? null : member.get("followeruser");
		}
		Map role = new HashMap();
		role.put("id", inRole);
		role.put("collectiverole", inRole);
		role.put("date", new Date());
		List<Map> roles = getTaskRoles(inTask);
		setRole(inTask, inCollectionId, roles, role, user, inNote);
		roles.add(role);
		inTask.setValue("taskroles", roles);
		archive.saveData("goaltask", inTask);
	}

	/** Changes the person and the note of the role that inCurrentUser has. */
	public void saveTaskRole(Data inTask, String inCollectionId, String inRole, String inCurrentUser, String inUser, String inNote)
	{
		List<Map> roles = getTaskRoles(inTask);
		Map role = requireRole(roles, inRole, inCurrentUser);
		setRole(inTask, inCollectionId, roles, role, emptyToNull(inUser), inNote);
		inTask.setValue("taskroles", roles);
		getMediaArchive().saveData("goaltask", inTask);
	}

	private void setRole(Data inTask, String inCollectionId, List<Map> inRoles, Map inRole, String inUser, String inNote)
	{
		String roleid = (String) inRole.get("collectiverole");
		Map same = findExactRole(inRoles, roleid, inUser);
		if (same != null && same != inRole)
		{
			throw new OpenEditException("This role is already on the task");
		}
		int count = 0;
		if (inUser != null)
		{
			if (!inUser.equals(inRole.get("roleuserid")))
			{
				requireOnTeam(inUser, inCollectionId);
			}
			// Also those from before the role went to someone else
			count = getMediaArchive().query("goaltaskuserrole").exact("roleuserid", inUser).exact("collectiverole", roleid).exact("goaltaskid", inTask.getId()).search().size();
		}
		inRole.put("roleuserid", inUser);
		inRole.put("actioncount", count);
		inRole.put("name", emptyToNull(inNote));
	}

	/** The actions stay, for the points of the person. */
	public void removeTaskRole(Data inTask, String inRole, String inUser)
	{
		List<Map> roles = getTaskRoles(inTask);
		roles.remove(requireRole(roles, inRole, inUser));
		inTask.setValue("taskroles", roles);
		getMediaArchive().saveData("goaltask", inTask);
	}

	/** +1 for the person who has the role. */
	public void addTaskAction(String inOwner, Data inTask, String inRole, String inUser)
	{
		requireRole(getTaskRoles(inTask), inRole, inUser);
		if (emptyToNull(inUser) == null)
		{
			throw new OpenEditException("Assign this role to a person first");
		}
		addAction(inOwner, inTask.getId(), inRole, inUser);
	}

	/** Lets everyone who has the chat open load the message of the goal again. */
	public void reloadMessage(String inMessageId)
	{
		MediaArchive archive = getMediaArchive();
		Data message = inMessageId == null ? null : archive.getData("chatterbox", inMessageId);
		if (message == null)
		{
			return; // The goal was not made from the chat
		}
		try
		{
			// The whole message, for apps that replace the one they have with it
			JSONObject reload = new JSONObject();
			for (String field : Arrays.asList("user", "channel", "message", "messageplain", "messagetype", "replytoid", "agentcontextvalues"))
			{
				if (message.get(field) != null)
				{
					reload.put(field, message.get(field));
				}
			}
			reload.putIfAbsent("messagetype", "message");
			Date date = DateStorageUtil.getStorageUtil().parseFromObject(message.getValue("date"));
			reload.put("date", DateStorageUtil.getStorageUtil().getJsonFormat().format(date == null ? new Date() : date));
			reload.put("catalogid", archive.getCatalogId());
			reload.put("messageid", message.getId());
			reload.put("command", "messagereload");
			reload.put(ChatServer.SILENT, true);
			ChatServer server = (ChatServer) archive.getBean("chatServer");
			server.broadcastMessage(reload);
		}
		catch (Exception ex)
		{
			log.error("Goal is saved, but the open chats were not told about message " + inMessageId, ex);
		}
	}

	private void setListValue(Data inData, String inField, String inValue)
	{
		if (inValue != null && inValue.equals(inData.get(inField)))
		{
			return; // Also a value that is no longer in the list
		}
		if (inValue == null || inValue.isBlank() || getMediaArchive().getCachedData(inField, inValue) == null)
		{
			throw new OpenEditException("Unknown " + inField + " " + inValue);
		}
		inData.setValue(inField, inValue);
	}

	private void setTeamUser(Data inData, String inField, String inUser, String inCollectionId)
	{
		String user = emptyToNull(inUser);
		if (user != null && !user.equals(inData.get(inField)))
		{
			requireOnTeam(user, inCollectionId);
		}
		inData.setValue(inField, user);
	}

	private void requireOnTeam(String inUser, String inCollectionId)
	{
		Data member =
			getMediaArchive().query("librarycollectionusers").exact("collectionid", inCollectionId).exact("ontheteam", "true").exact("followeruser", inUser).searchOne();
		if (member == null)
		{
			throw new OpenEditException("This person is not on the team");
		}
	}

	private Date parseDay(String inDay)
	{
		if (emptyToNull(inDay) == null)
		{
			return null;
		}
		try
		{
			return Date.from(LocalDate.parse(inDay).atStartOfDay(ZoneId.systemDefault()).toInstant());
		}
		catch (DateTimeParseException ex)
		{
			throw new OpenEditException("Not a date: " + inDay);
		}
	}

	private String emptyToNull(String inValue)
	{
		return inValue == null || inValue.isBlank() ? null : inValue.strip();
	}

}
