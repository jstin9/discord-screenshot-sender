package com.jstn9;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class ScreenshotSender implements ClientModInitializer {
	public static final String MOD_ID = "screenshot-sender";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final long SCREENSHOT_WAIT_TIMEOUT_MS = 8_000L;
	private static final long SCREENSHOT_POLL_INTERVAL_MS = 100L;
	private static final long MTIME_SKEW_TOLERANCE_MS = 1_500L;
	private static final int MIN_PNG_SIZE_BYTES = 33;

	private static final byte[] PNG_SIGNATURE = {
			(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
	};
	private static final byte[] PNG_IEND_CHUNK = {
			0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, (byte) 0xAE, 0x42, 0x60, (byte) 0x82
	};

	private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.build();

	private static final int MAX_TRACKED_FILES = 256;
	private final Set<String> processedFiles = Collections.synchronizedSet(
			Collections.newSetFromMap(new LinkedHashMap<>(MAX_TRACKED_FILES + 1, 0.75f, false) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
					return size() > MAX_TRACKED_FILES;
				}
			})
	);

	private KeyDownChecker keyDownChecker;
	private boolean wasScreenshotKeyPressedLastTick = false;

	@FunctionalInterface
	private interface KeyDownChecker {
		boolean isDown(Window window, int keyCode);
	}

	private record ReadyScreenshot(File file, byte[] bytes) {
	}

	@Override
	public void onInitializeClient() {
		this.keyDownChecker = resolveKeyDownChecker();
		LOGGER.info("Discord Screenshot Sender initialized");

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			boolean isPressed = isScreenshotKeyPressed(client);

			if (isPressed && !wasScreenshotKeyPressedLastTick) {
				LOGGER.debug("Screenshot key pressed. Waiting for Minecraft to finish writing screenshot...");

				File screenshotDir = new File(client.gameDirectory, "screenshots");
				String playerName = client.getUser().getName();
				UUID playerUuid = client.getUser().getProfileId();
				long triggerTime = System.currentTimeMillis();

				CompletableFuture.runAsync(() -> handleScreenshotAsync(screenshotDir, playerName, playerUuid, triggerTime));
			}

			wasScreenshotKeyPressedLastTick = isPressed;
		});
	}

	private boolean isScreenshotKeyPressed(Minecraft client) {
		if (client.getWindow() == null || client.options == null || client.options.keyScreenshot == null) {
			return false;
		}
		if (client.options.keyScreenshot.isUnbound()) {
			return false;
		}

		InputConstants.Key key = InputConstants.getKey(client.options.keyScreenshot.saveString());
		if (key.getType() == InputConstants.Type.MOUSE) {
			return client.options.keyScreenshot.isDown();
		}
		if ("SCANCODE".equals(key.getType().name())) {
			return client.options.keyScreenshot.isDown();
		}

		int keyCode = key.getValue();
		if (keyCode < 0) {
			return false;
		}
		return keyDownChecker.isDown(client.getWindow(), keyCode);
	}

	private static KeyDownChecker resolveKeyDownChecker() {
		MethodHandles.Lookup lookup = MethodHandles.publicLookup();
		try {
			// Minecraft 26.3+ (SDL): InputConstants.isKeyDown(int)
			MethodHandle sdlHandle = lookup.findStatic(
					InputConstants.class,
					"isKeyDown",
					MethodType.methodType(boolean.class, int.class)
			);
			return (window, keyCode) -> {
				try {
					return (boolean) sdlHandle.invokeExact(keyCode);
				} catch (Throwable t) {
					return false;
				}
			};
		} catch (NoSuchMethodException | IllegalAccessException ignored) {
		}

		try {
			// Minecraft 26.1 - 26.2 (GLFW): InputConstants.isKeyDown(Window, int)
			MethodHandle glfwHandle = lookup.findStatic(
					InputConstants.class,
					"isKeyDown",
					MethodType.methodType(boolean.class, Window.class, int.class)
			);
			return (window, keyCode) -> {
				try {
					return (boolean) glfwHandle.invokeExact(window, keyCode);
				} catch (Throwable t) {
					return false;
				}
			};
		} catch (NoSuchMethodException | IllegalAccessException e) {
			throw new IllegalStateException("Unsupported InputConstants.isKeyDown signature", e);
		}
	}

	private void handleScreenshotAsync(File screenshotDir, String playerName, UUID playerUuid, long triggerTime) {
		ScreenshotSenderConfig config = ScreenshotSenderConfig.getInstance();
		String webhookUrl = config.getDiscordTokenURL().trim();

		if (webhookUrl.isEmpty()) {
			notifyPlayer("error.screenshot_sender.missing_token");
			LOGGER.warn("Discord webhook URL is empty. Cannot send screenshot.");
			return;
		}

		URI webhookUri = parseWebhookUri(webhookUrl);
		if (webhookUri == null) {
			notifyPlayer("error.screenshot_sender.invalid_token");
			LOGGER.warn("Discord webhook URL is invalid.");
			return;
		}

		ReadyScreenshot ready = waitForCompletedScreenshot(screenshotDir, triggerTime);
		if (ready == null) {
			LOGGER.warn("Timed out waiting for completed screenshot PNG in {}", screenshotDir.getPath());
			return;
		}

		if (sendFileToDiscord(webhookUri, playerName, playerUuid, ready)) {
			if (config.isDeleteScreenshotAfterSending()) {
				deleteScreenshot(ready.file());
			}
		}
	}

	private ReadyScreenshot waitForCompletedScreenshot(File screenshotDir, long triggerTime) {
		long deadline = System.currentTimeMillis() + SCREENSHOT_WAIT_TIMEOUT_MS;
		long minModifiedTime = triggerTime - MTIME_SKEW_TOLERANCE_MS;

		while (System.currentTimeMillis() < deadline) {
			File candidate = findNewestUnprocessedPng(screenshotDir, minModifiedTime);

			if (candidate != null && candidate.isFile()) {
				try {
					byte[] bytes = Files.readAllBytes(candidate.toPath());
					if (isCompletePng(bytes)) {
						if (processedFiles.add(candidate.getName())) {
							LOGGER.info("Screenshot ready: {} ({} bytes)", candidate.getName(), bytes.length);
							return new ReadyScreenshot(candidate, bytes);
						}
					}
				} catch (IOException e) {
					LOGGER.debug("Screenshot file not readable yet: {}", candidate.getName(), e);
				}
			}

			try {
				Thread.sleep(SCREENSHOT_POLL_INTERVAL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				LOGGER.warn("Interrupted while waiting for screenshot file", e);
				return null;
			}
		}

		return null;
	}

	private File findNewestUnprocessedPng(File screenshotDir, long minModifiedTime) {
		File[] screenshots = screenshotDir.listFiles((dir, name) ->
				name.endsWith(".png") && !processedFiles.contains(name));

		if (screenshots == null || screenshots.length == 0) {
			return null;
		}

		File newest = null;
		long newestModified = Long.MIN_VALUE;
		for (File file : screenshots) {
			long modified = file.lastModified();
			if (modified >= minModifiedTime && modified >= newestModified) {
				newest = file;
				newestModified = modified;
			}
		}
		return newest;
	}

	private static boolean isCompletePng(byte[] data) {
		if (data == null || data.length < MIN_PNG_SIZE_BYTES) {
			return false;
		}
		for (int i = 0; i < PNG_SIGNATURE.length; i++) {
			if (data[i] != PNG_SIGNATURE[i]) {
				return false;
			}
		}
		int footerOffset = data.length - PNG_IEND_CHUNK.length;
		for (int i = 0; i < PNG_IEND_CHUNK.length; i++) {
			if (data[footerOffset + i] != PNG_IEND_CHUNK[i]) {
				return false;
			}
		}
		return true;
	}

	private static URI parseWebhookUri(String webhookUrl) {
		try {
			URI uri = URI.create(webhookUrl);
			String scheme = uri.getScheme();
			if (scheme == null || (!scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http"))) {
				return null;
			}
			if (uri.getHost() == null || uri.getHost().isBlank()) {
				return null;
			}
			return uri;
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static String buildAvatarUrl(String playerName, UUID playerUuid) {
		if (playerUuid != null && playerUuid.version() == 4) {
			return "https://crafthead.net/helm/" + playerUuid.toString().replace("-", "") + "/100";
		}
		String encodedName = URLEncoder.encode(playerName, StandardCharsets.UTF_8);
		return "https://crafthead.net/helm/" + encodedName + "/100";
	}

	private boolean sendFileToDiscord(URI webhookUri, String playerName, UUID playerUuid, ReadyScreenshot screenshot) {
		try {
			String avatarUrl = buildAvatarUrl(playerName, playerUuid);
			String safeFileName = screenshot.file().getName().replace("\"", "_");
			String boundary = "----DiscordScreenshotSender-" + UUID.randomUUID();

			ByteArrayOutputStream outputStream = new ByteArrayOutputStream(screenshot.bytes().length + 512);
			writeFormField(outputStream, boundary, "username", playerName);
			writeFormField(outputStream, boundary, "avatar_url", avatarUrl);

			outputStream.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
			outputStream.write(("Content-Disposition: form-data; name=\"files[0]\"; filename=\"" + safeFileName + "\"\r\n")
					.getBytes(StandardCharsets.UTF_8));
			outputStream.write("Content-Type: image/png\r\n\r\n".getBytes(StandardCharsets.UTF_8));
			outputStream.write(screenshot.bytes());
			outputStream.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

			HttpRequest request = HttpRequest.newBuilder()
					.uri(webhookUri)
					.timeout(Duration.ofSeconds(30))
					.header("Content-Type", "multipart/form-data; boundary=" + boundary)
					.POST(HttpRequest.BodyPublishers.ofByteArray(outputStream.toByteArray()))
					.build();

			HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

			if (response.statusCode() >= 200 && response.statusCode() < 300) {
				notifyPlayer("success.screenshot_sender.screenshot_sent");
				return true;
			}

			LOGGER.error("Discord webhook returned HTTP status {}", response.statusCode());
			notifyPlayer("error.screenshot_sender.invalid_token");
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.error("Interrupted while sending screenshot to Discord", e);
			notifyPlayer("error.screenshot_sender.invalid_token");
			return false;
		} catch (IOException e) {
			LOGGER.error("Failed to send screenshot to Discord", e);
			notifyPlayer("error.screenshot_sender.invalid_token");
			return false;
		}
	}

	private static void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
		out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
		out.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
	}

	private static void notifyPlayer(String translationKey) {
		Minecraft.getInstance().execute(() -> {
			Minecraft mcClient = Minecraft.getInstance();
			if (mcClient.player != null) {
				mcClient.player.sendSystemMessage(Component.translatable(translationKey));
			}
		});
	}

	private void deleteScreenshot(File screenshot) {
		try {
			if (Files.deleteIfExists(screenshot.toPath())) {
				LOGGER.info("Screenshot deleted successfully: {}", screenshot.getName());
			} else {
				LOGGER.warn("Screenshot file was already missing when trying to delete: {}", screenshot.getName());
			}
		} catch (IOException e) {
			LOGGER.error("Error deleting screenshot: {}", screenshot.getName(), e);
		}
	}
}
