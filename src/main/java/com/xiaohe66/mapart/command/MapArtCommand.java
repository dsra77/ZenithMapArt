package com.xiaohe66.mapart.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.zenith.command.api.Command;
import com.zenith.command.api.CommandCategory;
import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandUsage;
import com.zenith.discord.Embed;
import com.xiaohe66.mapart.MapArtPlugin;
import com.xiaohe66.mapart.module.CartographerModule;

import static com.mojang.brigadier.arguments.BoolArgumentType.bool;
import static com.mojang.brigadier.arguments.BoolArgumentType.getBool;
import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.zenith.Globals.MODULE;
import static com.xiaohe66.mapart.MapArtPlugin.CONFIG;

/**
 * {@code mapart} command: toggle the module, configure the schematic list / directory,
 * start and stop a printing session and show progress.
 */
public class MapArtCommand extends Command {

    private CartographerModule module() {
        return MODULE.get(CartographerModule.class);
    }

    @Override
    public CommandUsage commandUsage() {
        return CommandUsage.builder()
            .name("mapart")
            .category(CommandCategory.MODULE)
            .description("""
                Carpet map art cartographer (port of the Lotus 制图师 module).

                Put your .litematic files in the schematic folder, stand on the printing
                platform and run `mapart start`.
                """)
            .usageLines(
                "on/off",
                "start",
                "stop",
                "status",
                "schematics <name1,name2,...>",
                "dir <path>",
                "list",
                "frames",
                "printOnly <true/false>",
                "autoRename <true/false>",
                "pause <ticks>",
                "speed <blocksPerTick>",
                "restock <amount>"
            )
            .build();
    }

    @Override
    public LiteralArgumentBuilder<CommandContext> register() {
        return command("mapart")
            .then(literal("on").executes(c -> {
                CONFIG.cartographer.enabled = true;
                module().syncEnabledFromConfig();
                c.getSource().getEmbed().title("MapArt Cartographer ON").primaryColor();
            }))
            .then(literal("off").executes(c -> {
                CONFIG.cartographer.enabled = false;
                module().syncEnabledFromConfig();
                module().stop();
                c.getSource().getEmbed().title("MapArt Cartographer OFF").primaryColor();
            }))
            .then(literal("start").executes(c -> {
                CONFIG.cartographer.enabled = true;
                module().syncEnabledFromConfig();
                String result = module().start();
                c.getSource().getEmbed().title("MapArt started").addField("Queue", result).primaryColor();
            }))
            .then(literal("startClean").executes(c -> {
                CONFIG.cartographer.enabled = true;
                module().syncEnabledFromConfig();
                String result = module().startWithCleanup();
                c.getSource().getEmbed().title("MapArt started with board cleanup")
                    .addField("Queue", result).primaryColor();
            }))
            .then(literal("stop").executes(c -> {
                module().stop();
                c.getSource().getEmbed().title("MapArt stopped").primaryColor();
            }))
            .then(literal("status").executes(c -> {
                c.getSource().getEmbed().title("MapArt status")
                    .addField("State", module().status())
                    .addField("Remaining", String.valueOf(module().remaining()))
                    .primaryColor();
            }))
            .then(literal("schematics")
                .then(argument("names", greedyString()).executes(c -> {
                    CONFIG.cartographer.schematics = getString(c, "names").trim();
                    c.getSource().getEmbed().title("Schematics set")
                        .addField("Value", CONFIG.cartographer.schematics).primaryColor();
                })))
            .then(literal("dir")
                .then(argument("path", greedyString()).executes(c -> {
                    CONFIG.cartographer.schematicDir = getString(c, "path").trim();
                    c.getSource().getEmbed().title("Schematic directory set")
                        .addField("Path", CONFIG.cartographer.schematicDir).primaryColor();
                })))
            .then(literal("frames").executes(c -> {
                java.util.List<String> frames = module().describeFrames();
                c.getSource().getEmbed().title("Item frames (" + frames.size() + ")")
                    .addField("Frames", String.join("\n", frames))
                    .primaryColor();
            }))
            .then(literal("where").executes(c -> {
                String r = module().where();
                c.getSource().getEmbed().title("MapArt where").addField("Around", r).primaryColor();
            }))
            .then(literal("pillar").executes(c -> {
                String r = module().pillar();
                c.getSource().getEmbed().title("MapArt pillar").addField("Result", r).primaryColor();
            }))
            .then(literal("unstuck").executes(c -> {
                String r = module().unstuck();
                c.getSource().getEmbed().title("MapArt unstuck").addField("Result", r).primaryColor();
            }))
            .then(literal("list").executes(c -> {
                c.getSource().getEmbed().title("Schematic folder")
                    .addField("Path", CONFIG.cartographer.schematicDir)
                    .addField("Files", String.join(", ", listSchematics())).primaryColor();
            }))
            .then(literal("printOnly")
                .then(argument("value", bool()).executes(c -> {
                    CONFIG.cartographer.printOnly = getBool(c, "value");
                    c.getSource().getEmbed().title("printOnly set")
                        .addField("Value", String.valueOf(CONFIG.cartographer.printOnly)).primaryColor();
                })))
            .then(literal("autoRename")
                .then(argument("value", bool()).executes(c -> {
                    CONFIG.cartographer.autoRename = getBool(c, "value");
                    c.getSource().getEmbed().title("autoRename set")
                        .addField("Value", String.valueOf(CONFIG.cartographer.autoRename)).primaryColor();
                })))
            .then(literal("pause")
                .then(argument("ticks", integer(0)).executes(c -> {
                    CONFIG.cartographer.pauseTicks = getInteger(c, "ticks");
                    c.getSource().getEmbed().title("pauseTicks set")
                        .addField("Ticks", String.valueOf(CONFIG.cartographer.pauseTicks)).primaryColor();
                })))
            .then(literal("speed")
                .then(argument("perTick", integer(1, 20)).executes(c -> {
                    CONFIG.cartographer.placementsPerTick = getInteger(c, "perTick");
                    c.getSource().getEmbed().title("placementsPerTick set")
                        .addField("Per tick", String.valueOf(CONFIG.cartographer.placementsPerTick)).primaryColor();
                })))
            .then(literal("restock")
                .then(argument("amount", integer(0)).executes(c -> {
                    CONFIG.cartographer.extraRestock = getInteger(c, "amount");
                    c.getSource().getEmbed().title("extraRestock set")
                        .addField("Amount", String.valueOf(CONFIG.cartographer.extraRestock)).primaryColor();
                })));
    }

    private java.util.List<String> listSchematics() {
        return com.xiaohe66.mapart.util.SchematicFinder.list(CONFIG.cartographer.schematicDir);
    }

    @Override
    public void defaultEmbed(Embed embed) {
        embed.primaryColor()
            .addField("Enabled", toggleStr(CONFIG.cartographer.enabled))
            .addField("State", module() == null ? "n/a" : module().status())
            .addField("Schematic dir", CONFIG.cartographer.schematicDir)
            .addField("Schematics", CONFIG.cartographer.schematics)
            .addField("printOnly", String.valueOf(CONFIG.cartographer.printOnly))
            .addField("autoRename", String.valueOf(CONFIG.cartographer.autoRename));
    }
}
