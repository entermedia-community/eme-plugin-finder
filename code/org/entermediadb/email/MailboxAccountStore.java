package org.entermediadb.email;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

/**
 * The mail address and password each user connected, one encrypted file per user.
 *
 * These are files and not a table on purpose: every table can be read through services/lists.
 */
public class MailboxAccountStore
{
	/**
	 * @param username the login name; often the email address
	 * @param servers null for the mail server that the administrator set
	 */
	public record Account(String email, String username, String password, MailboxServers servers)
	{
		@Override
		public String toString()
		{
			return email; // never the password
		}
	}

	private static final int IV_LENGTH = 12;

	private final Path fieldFolder;
	private final Path fieldKeyFolder;

	/** @param inKeyFolder holds the encryption key; not in the data folder, so a copy of the data alone cannot be read */
	public MailboxAccountStore(File inFolder, File inKeyFolder)
	{
		fieldFolder = inFolder.toPath();
		fieldKeyFolder = inKeyFolder.toPath();
	}

	/** The user's account, or null when none is connected */
	public synchronized Account load(String inUserId) throws MailboxException
	{
		Path file = file(inUserId);
		if (!Files.exists(file))
		{
			return null;
		}
		try
		{
			byte[] stored = Base64.getDecoder().decode(Files.readString(file).trim());
			Cipher cipher = cipher(Cipher.DECRYPT_MODE, inUserId, Arrays.copyOf(stored, IV_LENGTH));
			byte[] clear = cipher.doFinal(stored, IV_LENGTH, stored.length - IV_LENGTH);
			JSONObject json = (JSONObject) new JSONParser().parse(new String(clear, StandardCharsets.UTF_8));
			String email = (String) json.get("email");
			String username = (String) json.get("username"); // not in accounts saved before other servers were possible
			JSONObject imap = (JSONObject) json.get("imap");
			MailboxServers servers = imap == null ? null : new MailboxServers(server(imap), server((JSONObject) json.get("smtp")), true);
			return new Account(email, username == null ? email : username, (String) json.get("password"), servers);
		}
		catch (Exception ex)
		{
			throw new MailboxException("The saved mail account cannot be read. Disconnect it and connect it again.", ex);
		}
	}

	public synchronized void save(String inUserId, Account inAccount) throws MailboxException
	{
		try
		{
			JSONObject json = new JSONObject();
			json.put("email", inAccount.email());
			json.put("username", inAccount.username());
			json.put("password", inAccount.password());
			if (inAccount.servers() != null)
			{
				json.put("imap", json(inAccount.servers().imap()));
				json.put("smtp", json(inAccount.servers().smtp()));
			}

			byte[] iv = new byte[IV_LENGTH];
			new SecureRandom().nextBytes(iv);
			byte[] secret = cipher(Cipher.ENCRYPT_MODE, inUserId, iv).doFinal(json.toJSONString().getBytes(StandardCharsets.UTF_8));
			byte[] stored = Arrays.copyOf(iv, iv.length + secret.length);
			System.arraycopy(secret, 0, stored, iv.length, secret.length);
			write(file(inUserId), Base64.getEncoder().encodeToString(stored));
		}
		catch (Exception ex)
		{
			throw new MailboxException("The mail account could not be saved", ex);
		}
	}

	public synchronized void delete(String inUserId) throws MailboxException
	{
		try
		{
			Files.deleteIfExists(file(inUserId));
		}
		catch (IOException ex)
		{
			throw new MailboxException("The mail account could not be removed", ex);
		}
	}

	private JSONObject json(MailboxServers.Server inServer)
	{
		JSONObject json = new JSONObject();
		json.put("host", inServer.host());
		json.put("port", inServer.port());
		json.put("starttls", inServer.starttls());
		return json;
	}

	private MailboxServers.Server server(JSONObject inJson)
	{
		return new MailboxServers.Server((String) inJson.get("host"), ((Number) inJson.get("port")).intValue(), Boolean.TRUE.equals(inJson.get("starttls")));
	}

	/** Hashed, so that a user id can never point outside the folder */
	private Path file(String inUserId)
	{
		try
		{
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(inUserId.getBytes(StandardCharsets.UTF_8));
			return fieldFolder.resolve(HexFormat.of().formatHex(hash) + ".account");
		}
		catch (GeneralSecurityException ex)
		{
			throw new IllegalStateException(ex);
		}
	}

	private Cipher cipher(int inMode, String inUserId, byte[] inIv) throws GeneralSecurityException, IOException
	{
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(inMode, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(128, inIv));
		cipher.updateAAD(inUserId.getBytes(StandardCharsets.UTF_8)); // a file copied to another user does not open
		return cipher;
	}

	private byte[] key() throws IOException
	{
		Path file = fieldKeyFolder.resolve("mailbox.key");
		if (!Files.exists(file))
		{
			Files.createDirectories(fieldKeyFolder);
			Files.writeString(fieldKeyFolder.resolve(".gitignore"), "*\n"); // branchpush commits every file it finds
			Path old = fieldFolder.resolve("mailbox.key"); // where the key was at first
			if (Files.exists(old))
			{
				write(file, Files.readString(old));
				Files.delete(old);
			}
			else
			{
				byte[] key = new byte[32];
				new SecureRandom().nextBytes(key);
				write(file, Base64.getEncoder().encodeToString(key));
			}
		}
		return Base64.getDecoder().decode(Files.readString(file).trim());
	}

	/** Writes the whole file or nothing, readable by the server's own user only */
	private void write(Path inFile, String inContent) throws IOException
	{
		Files.createDirectories(inFile.getParent());
		Path temp = Files.createTempFile(inFile.getParent(), "write", ".tmp");
		try
		{
			if (Files.getFileStore(temp).supportsFileAttributeView("posix"))
			{
				Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
			}
			Files.writeString(temp, inContent);
			Files.move(temp, inFile, StandardCopyOption.REPLACE_EXISTING);
		}
		finally
		{
			Files.deleteIfExists(temp);
		}
	}
}
