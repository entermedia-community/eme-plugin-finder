package org.entermediadb.inventory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.ai.AgentContext;
import org.entermediadb.ai.BaseAiManager;
import org.entermediadb.ai.llm.LlmResponse;
import org.entermediadb.asset.Asset;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.OpenEditException;
import org.openedit.data.Searcher;
import org.openedit.users.User;

/**
 * The MCP tools a chat uses to count stock from a photo and update cbinventoryitem. McpManager calls them
 * directly (no agent job), as the user the MCP connection is logged in as.
 *
 * Only staff (a cbrole row, or an administrator) may use them. Nothing is saved from a single call: a change
 * is proposed first, and applying it is refused until that person has written again in the chat, so a model
 * that skips asking cannot change the stock.
 */
public class InventoryToolManager extends BaseAiManager
{
	private static final Log log = LogFactory.getLog(InventoryToolManager.class);

	public static final String TOOL_PREFIX = "inventory_";
	protected static final long PROPOSAL_TTL_MS = 30 * 60 * 1000L;
	protected static final int MAX_MATCHES = 8;

	/** The one open proposal of each user, by user id; a new one replaces it */
	protected Map<String, Proposal> fieldProposals = new ConcurrentHashMap<String, Proposal>();

	protected static class Proposal
	{
		String id = UUID.randomUUID().toString().substring(0, 8);
		long created = System.currentTimeMillis();
		String itemid; // null to create a new item
		String name;
		String unit;
		String location;
		double quantity;
	}

	public boolean canUse(User inUser)
	{
		if (inUser == null)
		{
			return false;
		}
		if (inUser.isInGroup("administrators"))
		{
			return true;
		}
		return getMediaArchive().query("cbrole").exact("username", inUser.getId()).searchOne() != null;
	}

	/** Runs a tool and returns the text for the model; throws OpenEditException with a message it can act on */
	public String call(User inUser, String inTool, Map inArguments)
	{
		if (!canUse(inUser))
		{
			throw new OpenEditException("This person is not on the staff list, so they cannot see or change the inventory.");
		}
		Map arguments = inArguments == null ? new JSONObject() : inArguments;
		switch (inTool)
		{
		case "inventory_count_photo":
			return countPhoto(inUser, text(arguments, "product"));
		case "inventory_find":
			return find(text(arguments, "name"));
		case "inventory_propose":
			return propose(inUser, arguments);
		case "inventory_apply":
			return apply(inUser, text(arguments, "proposal_id"));
		default:
			throw new OpenEditException("Unknown tool " + inTool);
		}
	}

	/** Asks the vision server how many of the product are in the last photo this person sent */
	protected String countPhoto(User inUser, String inProduct)
	{
		if (inProduct == null)
		{
			throw new OpenEditException("product is required: ask which product to count.");
		}
		Data attachment = getMediaArchive().query("chatterboxattachment").exact("user", inUser.getId()).sort("dateDown").searchOne();
		Asset asset = attachment == null ? null : getMediaArchive().getAsset(attachment.get("assetid"));
		if (asset == null)
		{
			throw new OpenEditException("This person has not sent a photo yet. Ask them for one.");
		}
		String image = loadBase64Png(getMediaArchive().getOriginalContent(asset));
		if (image == null)
		{
			throw new OpenEditException("The photo could not be read. Ask for another one.");
		}

		AgentContext context = (AgentContext) getMediaArchive().getBean("baseAgentContext", false);
		context.putContextValue("product", JSONObject.escape(inProduct));
		LlmResponse response = getMediaArchive().getLlmConnection("vision").callOCRFunction(context, image, "inventory_count");
		JSONObject counted = response.getResponsePayload();
		if (counted == null || counted.get("estimated_total") == null)
		{
			log.error("Vision server gave no count for asset " + asset.getId() + ": " + response.getMessage());
			throw new OpenEditException("The photo could not be counted. Ask the person for the number or a clearer photo.");
		}
		counted.put("photo_sent", String.valueOf(attachment.get("date")));
		return counted.toJSONString();
	}

	protected String find(String inName)
	{
		if (inName == null)
		{
			throw new OpenEditException("name is required.");
		}
		List<MultiValued> matches = findItems(inName);
		if (matches.isEmpty())
		{
			return "No inventory item matches \"" + inName + "\". Ask the person if it should be created, and in which unit and location. Locations: " + locations();
		}
		StringBuilder out = new StringBuilder("Possible items, best match first:");
		for (MultiValued item : matches)
		{
			out.append("\n- item_id: ").append(item.getId()).append(" | name: ").append(item.getName()).append(" | current stock: ").append(format(stockOf(item)))
					.append(" ").append(unitOf(item)).append(" | location: ").append(locationName(item.get("location")));
		}
		return out.toString();
	}

	/** Items sharing words with the name, the ones sharing most first */
	protected List<MultiValued> findItems(String inName)
	{
		Set<String> wanted = words(inName);
		Map<MultiValued, Double> scores = new java.util.HashMap<MultiValued, Double>();
		Collection<Data> all = getMediaArchive().query("cbinventoryitem").all().search();
		for (Data hit : all)
		{
			Set<String> has = words(hit.getName());
			Set<String> shared = new HashSet<String>(has);
			shared.retainAll(wanted);
			if (!shared.isEmpty())
			{
				double score = 2.0 * shared.size() / (has.size() + wanted.size());
				if (score >= 0.3)
				{
					scores.put((MultiValued) hit, score);
				}
			}
		}
		List<MultiValued> found = new ArrayList<MultiValued>(scores.keySet());
		found.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
		return found.size() > MAX_MATCHES ? found.subList(0, MAX_MATCHES) : found;
	}

	/** Lower case words, without a plural s, so "Carrot" finds "Carrots" */
	protected Set<String> words(String inText)
	{
		Set<String> words = new HashSet<String>();
		if (inText != null)
		{
			for (String word : inText.toLowerCase().split("[^\\p{L}\\p{N}]+"))
			{
				if (word.length() > 3 && word.endsWith("s"))
				{
					word = word.substring(0, word.length() - 1);
				}
				if (!word.isEmpty())
				{
					words.add(word);
				}
			}
		}
		return words;
	}

	protected String propose(User inUser, Map inArguments)
	{
		Proposal proposal = new Proposal();
		proposal.quantity = quantity(inArguments.get("quantity"));
		proposal.itemid = text(inArguments, "item_id");
		String question;
		if (proposal.itemid != null)
		{
			Data item = loadItem(proposal.itemid);
			question = "Set " + item.getName() + " (" + locationName(item.get("location")) + ") from " + format(stockOf(item)) + " to " + format(proposal.quantity) + " " + unitOf(item) + "?";
		}
		else
		{
			proposal.name = text(inArguments, "new_item_name");
			proposal.unit = text(inArguments, "unit");
			proposal.location = text(inArguments, "location");
			if (proposal.name == null || proposal.unit == null || proposal.location == null)
			{
				throw new OpenEditException("Give item_id for an existing item, or new_item_name, unit and location for a new one.");
			}
			if (getMediaArchive().getData("cblocation", proposal.location) == null)
			{
				throw new OpenEditException("Unknown location " + proposal.location + ". Use one of these ids: " + locations());
			}
			for (Data existing : findItems(proposal.name))
			{
				if (words(existing.getName()).equals(words(proposal.name)) && proposal.location.equals(existing.get("location")))
				{
					throw new OpenEditException("That item already exists there: item_id " + existing.getId() + ". Propose an update to it instead.");
				}
			}
			question = "Create " + proposal.name + " at " + locationName(proposal.location) + " with a stock of " + format(proposal.quantity) + " " + proposal.unit + "?";
		}
		fieldProposals.put(inUser.getId(), proposal);
		return "Nothing is saved yet. proposal_id: " + proposal.id + "\nAsk the person exactly this and end your reply: " + question;
	}

	protected String apply(User inUser, String inProposalId)
	{
		Proposal proposal = fieldProposals.get(inUser.getId());
		if (proposal == null || !proposal.id.equals(inProposalId) || System.currentTimeMillis() - proposal.created > PROPOSAL_TTL_MS)
		{
			throw new OpenEditException("That proposal is not open any more. Propose the change again.");
		}
		if (!hasRepliedSince(inUser, proposal.created))
		{
			throw new OpenEditException("Not saved: the person has not answered yet. Ask them to confirm, end your reply, and wait for their message.");
		}
		// Taken out first, so the same proposal can never be saved twice
		if (!fieldProposals.remove(inUser.getId(), proposal))
		{
			throw new OpenEditException("That proposal is not open any more. Propose the change again.");
		}

		Searcher items = getMediaArchive().getSearcher("cbinventoryitem");
		Data item;
		double before = 0;
		if (proposal.itemid != null)
		{
			item = loadItem(proposal.itemid);
			before = stockOf(item);
		}
		else
		{
			item = items.createNewData();
			item.setName(proposal.name);
			item.setValue("unit", proposal.unit);
			item.setValue("location", proposal.location);
		}
		item.setValue("currentstock", proposal.quantity);
		items.saveData(item, inUser);

		// The finance app shows these as the item's history
		Data move = getMediaArchive().getSearcher("cbinventorymove").createNewData();
		move.setValue("item", item.getId());
		move.setValue("date", new Date());
		move.setValue("location", item.get("location"));
		move.setValue("quantitychange", proposal.quantity - before);
		move.setValue("movetype", "adjustment");
		move.setValue("notes", "Counted in chat by " + inUser.getId());
		getMediaArchive().getSearcher("cbinventorymove").saveData(move, inUser);

		log.info("Inventory " + item.getId() + " set from " + before + " to " + proposal.quantity + " by " + inUser.getId());
		return "Saved. " + item.getName() + " is now " + format(proposal.quantity) + " " + unitOf(item) + " (was " + format(before) + ").";
	}

	protected boolean hasRepliedSince(User inUser, long inTime)
	{
		MultiValued last = (MultiValued) getMediaArchive().query("chatterbox").exact("user", inUser.getId()).sort("dateDown").searchOne();
		Date date = last == null ? null : last.getDate("date");
		return date != null && date.getTime() > inTime;
	}

	protected Data loadItem(String inId)
	{
		Data item = getMediaArchive().getData("cbinventoryitem", inId);
		if (item == null)
		{
			throw new OpenEditException("No inventory item has the id " + inId + ". Use inventory_find to get it.");
		}
		return item;
	}

	protected double stockOf(Data inItem)
	{
		String stock = inItem.get("currentstock");
		return stock == null || stock.isEmpty() ? 0 : Double.parseDouble(stock);
	}

	protected String unitOf(Data inItem)
	{
		String unit = inItem.get("unit");
		return unit == null || unit.isEmpty() ? "units" : unit;
	}

	protected String locationName(String inId)
	{
		Data location = inId == null ? null : getMediaArchive().getCachedData("cblocation", inId);
		return location == null ? "no location" : location.getName();
	}

	protected String locations()
	{
		StringBuilder out = new StringBuilder();
		Collection<Data> all = getMediaArchive().query("cblocation").all().search();
		for (Data location : all)
		{
			out.append(out.length() == 0 ? "" : ", ").append(location.getId()).append(" (").append(location.getName()).append(")");
		}
		return out.toString();
	}

	protected double quantity(Object inValue)
	{
		try
		{
			double quantity = Double.parseDouble(String.valueOf(inValue).trim());
			if (quantity >= 0 && quantity <= 1000000)
			{
				return quantity;
			}
		}
		catch (NumberFormatException e)
		{
			// handled below
		}
		throw new OpenEditException("quantity must be the new total in stock, a number that is 0 or more.");
	}

	protected String text(Map inArguments, String inKey)
	{
		Object value = inArguments.get(inKey);
		String text = value == null ? "" : value.toString().trim();
		return text.isEmpty() ? null : text;
	}

	protected String format(double inNumber)
	{
		return inNumber == Math.rint(inNumber) ? String.valueOf((long) inNumber) : String.valueOf(inNumber);
	}
}
