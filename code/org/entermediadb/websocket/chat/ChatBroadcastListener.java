package org.entermediadb.websocket.chat;

import java.util.Map;
import org.openedit.Data;

public interface ChatBroadcastListener
{
	public void onBroadcast(Data channel, Map message);
}
