package com.xiaohe66.mapart;

import com.zenith.plugin.api.Plugin;
import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;
import com.xiaohe66.mapart.command.MapArtCommand;
import com.xiaohe66.mapart.module.CartographerModule;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;

/**
 * ZenithProxy plugin entry point.
 *
 * <p>Registers the cartographer module (port of the Lotus "制图师") and its command.</p>
 */
@Plugin(
    id = BuildConstants.PLUGIN_ID,
    version = BuildConstants.VERSION,
    description = "Carpet map art cartographer for ZenithProxy (port of Lotus 制图师)",
    url = "https://github.com/xiaohe66",
    authors = {"xiaohe66", "ported"},
    mcVersions = {BuildConstants.MC_VERSION}
)
public class MapArtPlugin implements ZenithProxyPlugin {

    public static MapArtConfig CONFIG;
    public static ComponentLogger LOG;

    @Override
    public void onLoad(PluginAPI pluginAPI) {
        LOG = pluginAPI.getLogger();
        LOG.info("MapArt cartographer loading...");
        CONFIG = pluginAPI.registerConfig(BuildConstants.PLUGIN_ID, MapArtConfig.class);
        pluginAPI.registerModule(new CartographerModule());
        pluginAPI.registerCommand(new MapArtCommand());
        LOG.info("MapArt cartographer loaded");
    }
}
