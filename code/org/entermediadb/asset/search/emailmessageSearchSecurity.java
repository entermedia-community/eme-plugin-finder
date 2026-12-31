package org.entermediadb.asset.search;

import org.openedit.WebPageRequest;
import org.openedit.data.SearchSecurity;
import org.openedit.data.Searcher;
import org.openedit.hittracker.SearchQuery;

/**
 * Stored mail is private: a search only finds the user's own, for administrators too. Without this,
 * services/lists/search would show it to everyone, as even guests can have the right to search tables.
 */
public class emailmessageSearchSecurity implements SearchSecurity
{
	public SearchQuery attachSecurity(WebPageRequest inPageRequest, Searcher inSearcher, SearchQuery inQuery)
	{
		if (inQuery.isSecurityAttached())
		{
			return inQuery;
		}
		if (!inQuery.isAndTogether())
		{
			// In an "or" query the owner would be one more alternative, so that query moves into an "and" query
			SearchQuery any = inSearcher.createSearchQuery();
			any.setAndTogether(false);
			any.getTerms().addAll(inQuery.getTerms());
			any.getChildren().addAll(inQuery.getChildren());
			inQuery.getTerms().clear();
			inQuery.getChildren().clear();
			inQuery.setAndTogether(true);
			inQuery.addChildQuery(any);
		}
		SearchQuery own = inSearcher.createSearchQuery();
		if (inPageRequest.getUser() == null)
		{
			own.addExact("id", "none");
			inQuery.setForceEmpty(true);
		}
		else
		{
			own.addExact("owner", inPageRequest.getUser().getId());
		}
		inQuery.addChildQuery(own);
		inQuery.setSecurityAttached(true);
		return inQuery;
	}
}
