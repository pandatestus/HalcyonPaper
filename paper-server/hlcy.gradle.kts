// Halcyon - what our servers never read stays out of the jar: no advancements, recipes, structures, world generation, chest and mob loot.
// The files stay in the project, so an update of Minecraft has nothing to merge. Blocks keep their drops, fishing its loot, biomes their names.
tasks.named<Jar>("jar") {
    val data = "data/minecraft"
    exclude(listOf("advancement", "recipe", "structure", "trial_spawner", "datapacks/trade_rebalance/data").map { "$data/$it/**" })
    exclude(
        listOf("archaeology", "barrels", "brush", "charged_creeper", "chests", "dispensers", "entities", "equipment", "pots", "shearing", "spawners", "gameplay/hero_of_the_village")
            .map { "$data/loot_table/$it/**" }
    )
    exclude(
        listOf("armadillo_shed", "cat_morning_gift", "chicken_lay", "panda_sneeze", "piglin_bartering", "sniffer_digging", "turtle_grow")
            .map { "$data/loot_table/gameplay/$it.json" }
    )
    // block_state_provider stays: clients get it
    exclude(
        listOf(
            "carver", "configured_carver", "configured_feature", "density_function", "feature", "flat_level_generator_preset", "material_condition", "material_rule",
            "multi_noise_biome_source_parameter_list", "noise", "noise_settings", "placed_feature", "processor_list", "structure", "structure_set", "template_pool", "world_preset"
        ).map { "$data/worldgen/$it/**" }
    )
    exclude(listOf("feature", "flat_level_generator_preset", "world_preset").map { "$data/tags/worldgen/$it/**" })
    // cats and villager trades still name these tags, so they stay, but empty
    filesMatching("$data/tags/worldgen/structure/*.json") {
        filter { line -> if (line.trim().startsWith("\"minecraft:") || line.trim().startsWith("\"#")) "" else line }
    }
    includeEmptyDirs = false
}
