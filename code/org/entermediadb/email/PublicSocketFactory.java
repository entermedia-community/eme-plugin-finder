package org.entermediadb.email;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;

import javax.net.SocketFactory;

/**
 * Sockets that only connect to addresses on the public internet.
 *
 * The address is checked when the socket connects, not by looking the name up before: a name can point to
 * another address the next time it is looked up.
 */
public class PublicSocketFactory extends SocketFactory
{
	public static class BlockedAddressException extends IOException
	{
		private static final long serialVersionUID = 1L;

		public BlockedAddressException()
		{
			super("Not a public address");
		}
	}

	@Override
	public Socket createSocket()
	{
		return new Socket()
		{
			@Override
			public void connect(SocketAddress inAddress, int inTimeout) throws IOException
			{
				InetAddress address = inAddress instanceof InetSocketAddress ? ((InetSocketAddress) inAddress).getAddress() : null;
				if (address != null && !isPublic(address)) // null: the name does not exist, which fails below
				{
					throw new BlockedAddressException();
				}
				super.connect(inAddress, inTimeout);
			}
		};
	}

	public static boolean isPublic(InetAddress inAddress)
	{
		if (inAddress.isAnyLocalAddress() || inAddress.isLoopbackAddress() || inAddress.isLinkLocalAddress() || inAddress.isSiteLocalAddress() || inAddress.isMulticastAddress())
		{
			return false;
		}
		byte[] bytes = inAddress.getAddress();
		int first = bytes[0] & 0xff;
		int second = bytes[1] & 0xff;
		if (inAddress instanceof Inet4Address)
		{
			return !(first == 0 || first >= 240 // reserved
				|| first == 100 && second >= 64 && second < 128 // carrier networks, also Tailscale
				|| first == 192 && second == 0 && bytes[2] == 0 // protocol assignments
				|| first == 198 && (second == 18 || second == 19)); // network tests
		}
		// Only global unicast (2000::/3), without the ranges that hold an IPv4 address: 6to4 and Teredo
		return (first & 0xe0) == 0x20 && !(first == 0x20 && second == 0x02) && !(first == 0x20 && second == 0x01 && bytes[2] == 0 && bytes[3] == 0);
	}

	@Override
	public Socket createSocket(String inHost, int inPort) throws IOException
	{
		return connected(new InetSocketAddress(inHost, inPort));
	}

	@Override
	public Socket createSocket(InetAddress inHost, int inPort) throws IOException
	{
		return connected(new InetSocketAddress(inHost, inPort));
	}

	@Override
	public Socket createSocket(String inHost, int inPort, InetAddress inLocalHost, int inLocalPort) throws IOException
	{
		return createSocket(inHost, inPort);
	}

	@Override
	public Socket createSocket(InetAddress inHost, int inPort, InetAddress inLocalHost, int inLocalPort) throws IOException
	{
		return createSocket(inHost, inPort);
	}

	private Socket connected(SocketAddress inAddress) throws IOException
	{
		Socket socket = createSocket();
		socket.connect(inAddress, 10000);
		return socket;
	}
}
