package com.jstn9;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class ScreenshotSenderConfig {
	private static final Path CONFIG_PATH = FabricLoader.getInstance()
			.getConfigDir()
			.resolve("discord-screenshot-sender.json");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static volatile ScreenshotSenderConfig instance;

	private String discordTokenURL = "";
	private boolean deleteScreenshotAfterSending = false;

	private ScreenshotSenderConfig() {
	}

	public static ScreenshotSenderConfig getInstance() {
		ScreenshotSenderConfig current = instance;
		if (current == null) {
			synchronized (ScreenshotSenderConfig.class) {
				current = instance;
				if (current == null) {
					current = loadConfig();
					instance = current;
				}
			}
		}
		return current;
	}

	private static ScreenshotSenderConfig loadConfig() {
		if (Files.exists(CONFIG_PATH)) {
			try (Reader reader = Files.newBufferedReader(CONFIG_PATH, StandardCharsets.UTF_8)) {
				ScreenshotSenderConfig loaded = GSON.fromJson(reader, ScreenshotSenderConfig.class);
				if (loaded != null) {
					if (loaded.discordTokenURL == null) {
						loaded.discordTokenURL = "";
					}
					return loaded;
				}
			} catch (IOException | JsonParseException e) {
				ScreenshotSender.LOGGER.error("Failed to load config from {}, using defaults", CONFIG_PATH, e);
			}
		}
		return new ScreenshotSenderConfig();
	}

	public synchronized void saveConfig() {
		try {
			Path parent = CONFIG_PATH.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path tempFile = CONFIG_PATH.resolveSibling(CONFIG_PATH.getFileName() + ".tmp");
			try (Writer writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
				GSON.toJson(this, writer);
			}
			Files.move(tempFile, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			ScreenshotSender.LOGGER.error("Failed to save config to {}", CONFIG_PATH, e);
		}
	}

	public String getDiscordTokenURL() {
		return discordTokenURL != null ? discordTokenURL : "";
	}

	public void setDiscordTokenURL(String discordTokenURL) {
		this.discordTokenURL = discordTokenURL != null ? discordTokenURL.trim() : "";
	}

	public boolean isDeleteScreenshotAfterSending() {
		return deleteScreenshotAfterSending;
	}

	public void setDeleteScreenshotAfterSending(boolean deleteScreenshotAfterSending) {
		this.deleteScreenshotAfterSending = deleteScreenshotAfterSending;
	}
}
