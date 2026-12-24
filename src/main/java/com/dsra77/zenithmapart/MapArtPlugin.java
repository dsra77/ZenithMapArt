package com.dsra77.zenithmapart;

import com.zenith.plugin.api.Plugin;
import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;
import com.dsra77.zenithmapart.command.MapArtCommand;
import com.dsra77.zenithmapart.module.CartographerModule;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;

/**
 * ZenithProxy plugin entry point.
 *
 * <p>Registers the cartographer module and its command.</p>
 */
@Plugin(
    id = BuildConstants.PLUGIN_ID,
    version = BuildConstants.VERSION,
    description = "Carpet map art cartographer for ZenithProxy",
    url = "https://github.com/dsra77/ZenithMapArt",
    authors = {"dsra77"},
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
        CartographerModule module = new CartographerModule();
        pluginAPI.registerModule(module);
        module.writeStatusSnapshot();
        pluginAPI.registerCommand(new MapArtCommand());
        LOG.info("MapArt cartographer loaded");
    }
}
