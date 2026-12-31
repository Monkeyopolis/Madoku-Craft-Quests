package madoku.craft.quests;

import net.fabricmc.api.ModInitializer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MadokuCraftQuests implements ModInitializer {
	public static final String MOD_ID = "madoku-craft-quests";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		LOGGER.info("Madoku Craft Quests initialized.");
	}
}
