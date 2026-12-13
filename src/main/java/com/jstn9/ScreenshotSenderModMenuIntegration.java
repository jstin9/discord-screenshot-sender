package com.jstn9;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class ScreenshotSenderModMenuIntegration implements ModMenuApi {

	@Override
	public ConfigScreenFactory<?> getModConfigScreenFactory() {
		return this::createConfigScreen;
	}

	private Screen createConfigScreen(Screen parent) {
		ScreenshotSenderConfig config = ScreenshotSenderConfig.getInstance();

		ConfigBuilder builder = ConfigBuilder.create()
				.setParentScreen(parent)
				.setTitle(Component.translatable("config.screenshot_sender.title"));

		ConfigCategory general = builder.getOrCreateCategory(Component.translatable("config.screenshot_sender.general"));
		ConfigEntryBuilder entryBuilder = builder.entryBuilder();

		general.addEntry(entryBuilder
				.startStrField(Component.translatable("config.screenshot_sender.discord_token"), config.getDiscordTokenURL())
				.setDefaultValue("")
				.setSaveConsumer(config::setDiscordTokenURL)
				.setTooltip(Component.translatable("config.screenshot_sender.discord_token.tooltip"))
				.build()
		);

		general.addEntry(entryBuilder
				.startBooleanToggle(Component.translatable("config.screenshot_sender.delete_after_sending"), config.isDeleteScreenshotAfterSending())
				.setDefaultValue(false)
				.setSaveConsumer(config::setDeleteScreenshotAfterSending)
				.build()
		);

		builder.setSavingRunnable(config::saveConfig);

		return builder.build();
	}
}
