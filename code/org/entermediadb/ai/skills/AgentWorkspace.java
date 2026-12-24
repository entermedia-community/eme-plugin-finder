package org.entermediadb.ai.skills;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.modules.BaseMediaModule;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.OpenEditException;
import org.openedit.data.Searcher;
import org.openedit.repository.ContentItem;
import org.openedit.users.User;
import org.openedit.users.UserManager;
import org.openedit.util.JSONParser;

/**
 * A module (bean AgentWorkspace) for the folder a employee's OpenCode sessions work in, and the
 * permissions those sessions run with.
 *
 * Every user has a folder in the home of the user the server runs as (in Docker
 * /home/entermedia/workspaces/[userid]). It is the session folder, so the user's files are in it,
 * next to the config OpenCode reads from it:
 *
 * [userid]/opencode.json the user's own OpenCode config (from the template opencodeuser.json).
 * Written by the server only. [userid]/.agents/skills/ the user's own skills
 *
 * The sessions may read these but never change them (see PROTECTED): a session that could write
 * them could add an MCP server, instructions or a skill that every later session of that user would
 * load. Sessions may not leave the folder either. The folder must not sit inside another project:
 * OpenCode also loads skills from every parent folder, and a session in a git repository can read
 * all of it. A user's id can never leave the workspaces folder (see requireSafeUserId).
 */
public class AgentWorkspace extends BaseMediaModule
{
	/**
	 * Letters, digits and . _ @ - only, starting with a letter or digit, so an id can never walk out of
	 * the workspaces folder
	 */
	protected static final Pattern SAFE_USER_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._@-]*$");

	/** A skill is a folder with a SKILL.md in it; the folder name is the skill's id */
	protected static final String SKILL_FILE = "SKILL.md";

	/**
	 * Environment variable that moves the workspaces folder (default: workspaces in the home of the
	 * user running the server)
	 */
	public static final String ROOT_ENV = "EME_WORKSPACES_ROOT";

	public String requireSafeUserId(String inUserId)
	{
		if (inUserId == null || !SAFE_USER_ID.matcher(inUserId).matches() || inUserId.contains(".."))
		{
			throw new OpenEditException("Not a usable user id for an employee workspace: " + inUserId);
		}
		return inUserId;
	}

	/**
	 * The user whose workspace a chat runs in: the channel's workspaceuser when it has one (the public
	 * sales bot runs in the sales person's workspace, set in the xconf), otherwise the channel's own
	 * user.
	 */
	public String workspaceUserOf(Data inChannel)
	{
		String workspaceuser = inChannel.get("workspaceuser");
		if (workspaceuser != null && !workspaceuser.trim().isEmpty())
		{
			return workspaceuser.trim();
		}
		return inChannel.get("user");
	}

	/** The folder that holds every user's folder */
	public File root()
	{
		String configured = System.getenv(ROOT_ENV);
		if (configured != null && !configured.trim().isEmpty())
		{
			return new File(configured.trim());
		}
		return new File(System.getProperty("user.home"), "workspaces");
	}

	/**
	 * The user's own folder (holds their config and skills). The user id comes from the chat channel,
	 * never from a request.
	 */
	public File userFolder(String inUserId)
	{
		return new File(root(), requireSafeUserId(inUserId));
	}

	/**
	 * What a session may not write: every file OpenCode loads config, instructions or skills from in
	 * the session folder
	 */
	protected static final String[] PROTECTED = {"opencode.json", "opencode.jsonc", "AGENTS.md", "CLAUDE.md", ".agents/**", ".claude/**", ".opencode/**"};

	/** Written as {userid} in the template; replaced with the user's id in the copy each user gets */
	public static final String USER_ID_PLACEHOLDER = "{userid}";

	/** What a user's own opencode.json starts as when the template is not there */
	protected static final String STARTER_CONFIG = "{\n\t\"$schema\": \"https://opencode.ai/config.json\"\n}\n";

	/**
	 * The user's folder, which is the session folder, created on first use together with the user's own
	 * opencode.json, copied from the template webapp/system/workspaces/opencodeuser.json, with every
	 * {userid} in it replaced by the user's id (an existing one is never touched, so a changed template
	 * only reaches new users). This is the folder to give OpenCode as the session's directory.
	 */
	public File folderFor(MediaArchive inArchive, String inUserId)
	{
		return folderFor(inArchive, inUserId, inUserId);
	}

	/**
	 * Like {@link #folderFor(MediaArchive, String)}, with the skills and AGENTS.md of another id: a WhatsApp
	 * sender works in their own folder with the skills of the profile they write to.
	 */
	public File folderFor(MediaArchive inArchive, String inUserId, String inSkillsId)
	{
		File user = userFolder(inUserId);
		if (!user.isDirectory() && !user.mkdirs() && !user.isDirectory())
		{
			throw new OpenEditException("Could not create the employee workspace " + user.getAbsolutePath());
		}
		File config = new File(user, "opencode.json");
		if (!config.exists())
		{
			// create a system link to the template if it exists, otherwise write the starter config
			ContentItem template = inArchive.getPageManager().getRepository().get("/system/workspaces/opencodeuser.json");
			if (template != null && template.exists())
			{
				// Copy the template content into the user's config
				try
				{
					// the id passed requireSafeUserId, so it is safe inside JSON
					String text = userConfigTemplate(inArchive).replace(USER_ID_PLACEHOLDER, inUserId);
					Files.write(config.toPath(), text.getBytes(StandardCharsets.UTF_8));
				}
				catch (IOException e)
				{
					throw new OpenEditException("Could not write " + config.getAbsolutePath(), e);
				}
			}
		}
		syncSkills(inArchive, inSkillsId, user);
		syncInstructions(inArchive, inSkillsId, user);
		// Create the .env file for the user if it doesn't exist
		File env = new File(user, ".env");
		if (!env.exists())
		{
			// Generate EME_KEY_ID and EME_PRIVATE_KEY for the user
			String[] keyPair = generateEdKeyPair();

			Searcher keys = inArchive.getSearcherManager().getSearcher("system", "userkey");
			Data key = keys.createNewData();
			key.setValue("userid", inUserId);
			key.setValue("created", new Date());

			key.setValue("label", "EME App logging in to " + inArchive.getCatalogSettingValue("siteroot"));
			key.setValue("keytype", "publickey");
			key.setValue("algorithm", "Ed25519");
			key.setValue("publickey", keyPair[0]);
			key.setValue("enabled", true);
			key.setValue("lastused", new Date());
			keys.saveData(key);

			try
			{
				// save EME_USER and Ed25519 key pair to the .env file
				StringBuilder envContent = new StringBuilder();
				envContent.append("EME_USER=").append(inUserId).append("\n");
				envContent.append("EME_KEY_ID=").append(keyPair[0]).append("\n");
				envContent.append("EME_PRIVATE_KEY=").append(keyPair[1]).append("\n");
				Files.write(env.toPath(), envContent.toString().getBytes(StandardCharsets.UTF_8));
			}
			catch (IOException e)
			{
				throw new OpenEditException("Could not create " + env.getAbsolutePath(), e);
			}
		}
		return user;
	}

	/**
	 * Logs the sessions in a user's folder in to this server's MCP tools as that user, by writing an
	 * application password into their opencode.json. Does nothing while the one there still works.
	 */
	@SuppressWarnings("unchecked")
	public void connectMcp(MediaArchive inArchive, String inUserId)
	{
		File config = new File(userFolder(inUserId), "opencode.json");
		UserManager users = inArchive.getUserManager();
		try
		{
			JSONObject json = config.isFile() ? (JSONObject) new JSONParser().parse(new String(Files.readAllBytes(config.toPath()), StandardCharsets.UTF_8)) : new JSONObject();
			JSONObject mcp = child(json, "mcp");
			JSONObject server = child(child(mcp, "servers"), "eme");
			JSONObject headers = child(server, "headers");
			String authorization = (String) headers.get("Authorization");
			User current = authorization == null ? null : users.getUserByBearerToken(authorization.substring("Bearer ".length()));
			if (current != null && inUserId.equals(current.getId()))
			{
				return;
			}

			String secret = users.getStringEncryption().generateAppSecret();
			Searcher keys = inArchive.getSearcherManager().getSearcher("system", "userkey");
			Data key = keys.createNewData();
			key.setId(UUID.randomUUID().toString().replace("-", ""));
			key.setValue("userid", inUserId);
			key.setValue("label", "Chat session tools");
			key.setValue("created", new Date());
			key.setValue("enabled", true);
			key.setValue("keytype", "apppassword");
			key.setValue("algorithm", "SHA-256");
			key.setValue("secrethash", users.getStringEncryption().getSha256(secret));
			keys.saveData(key);

			headers.put("Authorization", "Bearer " + users.getStringEncryption().createAppPassword(key.getId(), secret));
			server.put("type", "remote");
			server.put("url", "http://localhost:8080/" + inArchive.getMediaDbId() + "/ai/mcp/");
			server.put("oauth", false);
			child(server, "timeout").put("execution", 120000); // counting a photo takes a while
			server.put("codemode", false); // plain tools; small models do badly at writing code to call them
			mcp.remove("eme-mediadb"); // from the template, in a form OpenCode v2 does not read
			Files.write(config.toPath(), json.toJSONString().getBytes(StandardCharsets.UTF_8));
			Files.setPosixFilePermissions(config.toPath(), PosixFilePermissions.fromString("rw-------"));
		}
		catch (Exception e)
		{
			throw new OpenEditException("Could not set up the tools in " + config.getAbsolutePath(), e);
		}
	}

	@SuppressWarnings("unchecked")
	private JSONObject child(JSONObject inParent, String inKey)
	{
		JSONObject child = (JSONObject) inParent.get(inKey);
		if (child == null)
		{
			child = new JSONObject();
			inParent.put(inKey, child);
		}
		return child;
	}

	/** Whether the project has a skills folder for this id */
	public boolean hasSkills(MediaArchive inArchive, String inUserId)
	{
		return sourceSkills(inArchive, inUserId) != null;
	}

	/**
	 * Generate an Ed25519 key pair for the user. The key pair is returned as base64url encoded [keyId,
	 * privateKey] where keyId is a unique identifier (timestamp+random) and privateKey is the PKCS#8
	 * encoded private key.
	 * 
	 * @return [keyId, privateKey] as base64url strings
	 */
	protected String[] generateEdKeyPair()
	{
		try
		{
			// Generate Ed25519 key pair
			java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("Ed25519");
			java.security.KeyPair pair = kpg.generateKeyPair();

			// Encode both keys as base64url
			java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
			String publicKeyBase64url = encoder.encodeToString(pair.getPublic().getEncoded());
			String privateKeyBase64url = encoder.encodeToString(pair.getPrivate().getEncoded());

			// Generate a unique key ID: use a hash of the public key + timestamp
			String keyId = System.currentTimeMillis() + "_" + publicKeyBase64url.substring(0, Math.min(16, publicKeyBase64url.length()));

			// Save the key

			return new String[] {keyId, privateKeyBase64url};
		}
		catch (Exception e)
		{
			throw new OpenEditException("Failed to generate Ed25519 key pair: " + e.getMessage(), e);
		}
	}

	/**
	 * The text of the user config template, or a bare starter when there is no template (or no archive
	 * to find it with)
	 */
	protected String userConfigTemplate(MediaArchive inArchive)
	{
		if (inArchive == null)
		{
			return STARTER_CONFIG;
		}
		ContentItem template = inArchive.getPageManager().getRepository().get("/system/workspaces/opencodeuser.json");
		File file = new File(template.getAbsolutePath());
		if (!file.isFile())
		{
			return STARTER_CONFIG;
		}
		try
		{
			return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
		}
		catch (IOException e)
		{
			throw new OpenEditException("Could not read " + file.getAbsolutePath(), e);
		}
	}

	/** The body of the AGENTS.md of a sales workspace that has no skills yet */
	protected static final String NO_SKILL_INSTRUCTIONS =
		"No skill created yet, reply to all chat stating that until a skill is created, the bot cannot answer questions. The skill must be created in the project, in /site/[profile_id]/skills, and then the workspace will get it automatically.";

	/**
	 * Starts the workspace of a sales bot user that has no skills folder in the project with only an
	 * AGENTS.md, headed by the name of their sales profile, telling the bot it has no skill yet. Does
	 * nothing once the workspace exists. Call it before folderFor, which creates the workspace.
	 */
	public void seedSalesWorkspace(MediaArchive inArchive, String inUserId, String inProfileName)
	{
		File user = userFolder(inUserId);
		if (user.exists() || sourceSkills(inArchive, inUserId) != null)
		{
			return;
		}
		if (!user.mkdirs() && !user.isDirectory())
		{
			throw new OpenEditException("Could not create the employee workspace " + user.getAbsolutePath());
		}
		File instructions = new File(user, "AGENTS.md");
		try
		{
			String text = "# " + inProfileName + "\n\n" + NO_SKILL_INSTRUCTIONS + "\n";
			Files.write(instructions.toPath(), text.getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException e)
		{
			throw new OpenEditException("Could not write " + instructions.getAbsolutePath(), e);
		}
	}

	/** The ids of the skills in the user's workspace, without the shared ones */
	public Set<String> workspaceSkills(String inUserId)
	{
		return skillIds(new File(userFolder(inUserId), ".agents/skills"));
	}

	/**
	 * The folder a user's skills are kept in inside the project: /site/[profile_id]/skills
	 * (webapp/site/eChristopher/skills). A user with such a folder gets exactly those skills. The
	 * shared skills are not offered to them (see skillsFor).
	 */
	protected File sourceSkills(MediaArchive inArchive, String inUserId)
	{
		ContentItem source = inArchive.getPageManager().getRepository().get("/site/" + requireSafeUserId(inUserId) + "/skills");
		File folder = source == null ? null : new File(source.getAbsolutePath());
		return folder != null && folder.isDirectory() ? folder : null;
	}

	/**
	 * Copies the user's skills from the project into [userid]/.agents/skills, on every call, so an
	 * edited skill reaches the next session. It copies (not links) because a session may not read
	 * outside its folder. A file is copied only when it differs; nothing is deleted from the workspace,
	 * remove a retired skill there by hand.
	 */
	protected void syncSkills(MediaArchive inArchive, String inUserId, File inUserFolder)
	{
		File source = sourceSkills(inArchive, inUserId);
		if (source == null)
		{
			return;
		}
		copyChanged(source, new File(inUserFolder, ".agents/skills"));
	}

	/**
	 * Copies /site/[userid]/AGENTS.md, the instructions OpenCode reads in every session, into the
	 * user's folder
	 */
	protected void syncInstructions(MediaArchive inArchive, String inUserId, File inUserFolder)
	{
		ContentItem source = inArchive.getPageManager().getRepository().get("/site/" + requireSafeUserId(inUserId) + "/AGENTS.md");
		if (source == null || !source.exists())
		{
			return;
		}
		try
		{
			Files.copy(new File(source.getAbsolutePath()).toPath(), new File(inUserFolder, "AGENTS.md").toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
		catch (IOException e)
		{
			throw new OpenEditException("Could not copy AGENTS.md to " + inUserFolder.getAbsolutePath(), e);
		}
	}

	protected void copyChanged(File inFrom, File inTo)
	{
		File[] children = inFrom.listFiles();
		if (children == null)
		{
			return;
		}
		inTo.mkdirs();
		for (File child : children)
		{
			File target = new File(inTo, child.getName());
			if (child.isDirectory())
			{
				copyChanged(child, target);
			}
			else if (!target.isFile() || target.length() != child.length() || target.lastModified() < child.lastModified())
			{
				try
				{
					Files.copy(child.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
				}
				catch (IOException e)
				{
					throw new OpenEditException("Could not copy " + child.getAbsolutePath() + " to " + target.getAbsolutePath(), e);
				}
			}
		}
	}

	/** The ids of the skills in a folder of skills, empty when there is none */
	protected Set<String> skillIds(File inSkillsFolder)
	{
		Set<String> ids = new LinkedHashSet<String>();
		File[] children = inSkillsFolder == null ? null : inSkillsFolder.listFiles();
		if (children != null)
		{
			for (File child : children)
			{
				if (child.isDirectory() && new File(child, SKILL_FILE).isFile())
				{
					ids.add(child.getName());
				}
			}
		}
		return ids;
	}

	/** The shared skills every user gets (webapp/system/workspaces/skills) and the user's own, by id */
	public Set<String> skillsFor(MediaArchive inArchive, String inUserId)
	{
		Set<String> ids = new LinkedHashSet<String>();
		if (sourceSkills(inArchive, inUserId) != null)
		{
			// A user with a skills folder in the project (the sales bot) gets only those
			ids.addAll(skillIds(new File(userFolder(inUserId), ".agents/skills")));
			return ids;
		}
		ContentItem shared = inArchive.getPageManager().getRepository().get("/system/workspaces/skills");
		ids.addAll(skillIds(new File(shared.getAbsolutePath())));
		ids.addAll(skillIds(new File(userFolder(inUserId), ".agents/skills")));
		return ids;
	}

	/**
	 * Rules for the user's sessions, in OpenCode's {action, resource, effect} form. Later rules
	 * override earlier ones, so everything is allowed first and the exceptions follow. The shell and
	 * anything outside the session folder are denied, as is writing the config and skills in it
	 * (PROTECTED), as are the web tools and sub-agents. Only the shared skills and the user's own may
	 * be used (the personal skills of whoever runs the OpenCode service, and the built-in ones, are
	 * hidden). A denied tool fails in the session (a session.tool.failed event) and nobody is asked for
	 * approval.
	 */
	@SuppressWarnings("unchecked")
	public JSONArray permissions(MediaArchive inArchive, String inUserId)
	{
		JSONArray rules = new JSONArray();
		rules.add(rule("*", "*", "allow"));
		// "question" stays denied until the chat can show OpenCode's question forms and send the answers
		// back
		for (String denied : new String[] {"shell", "external_directory", "webfetch", "websearch", "browser", "question", "subagent"})
		{
			rules.add(rule(denied, "*", "deny"));
		}
		for (String path : PROTECTED)
		{
			rules.add(rule("edit", path, "deny"));
		}
		rules.add(rule("skill", "*", "deny"));
		for (String skill : skillsFor(inArchive, inUserId))
		{
			rules.add(rule("skill", skill, "allow"));
		}
		return rules;
	}

	@SuppressWarnings("unchecked")
	protected JSONObject rule(String inAction, String inResource, String inEffect)
	{
		JSONObject rule = new JSONObject();
		rule.put("action", inAction);
		rule.put("resource", inResource);
		rule.put("effect", inEffect);
		return rule;
	}
}
