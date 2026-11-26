package net.solecraft.networkcompression.transport.wire;

import java.util.*;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;

/** NEB 1.21.11 wire adapter; path table derived from Conflux-Union/NotEnoughBandwidth
 * commit 92edd82f24ec96ca1378c980538b8f6a94f820e3, GPL-3.0. */
public final class NebIndex {
    public static final List<String> VANILLA_PATHS = List.of(
            // S2C packets
            "bundle", "bundle_delimiter",
            "add_entity", "animate", "award_stats",
            "block_changed_ack", "block_destruction", "block_entity_data", "block_event", "block_update",
            "boss_event", "change_difficulty",
            "chunk_batch_finished", "chunk_batch_start", "chunks_biomes",
            "clear_titles", "command_suggestions", "commands",
            "container_close", "container_set_content", "container_set_data", "container_set_slot",
            "cooldown", "custom_chat_completions",
            "damage_event", "debug_sample", "delete_chat", "disguised_chat",
            "entity_event", "entity_position_sync", "explode",
            "forget_level_chunk", "game_event",
            "horse_screen_open", "hurt_animation", "initialize_border",
            "level_chunk_with_light", "level_event", "level_particles", "light_update",
            "login", "map_item_data", "merchant_offers",
            "move_entity_pos", "move_entity_pos_rot", "move_minecart_along_track",
            "move_entity_rot", "move_vehicle",
            "open_book", "open_screen", "open_sign_editor",
            "place_ghost_recipe", "player_abilities", "player_chat",
            "player_combat_end", "player_combat_enter", "player_combat_kill",
            "player_info_remove", "player_info_update", "player_look_at",
            "player_position", "player_rotation",
            "projectile_power",
            "recipe_book_add", "recipe_book_remove", "recipe_book_settings",
            "remove_entities", "remove_mob_effect", "respawn", "rotate_head",
            "section_blocks_update", "select_advancements_tab", "server_data",
            "set_action_bar_text", "set_border_center", "set_border_lerp_size",
            "set_border_size", "set_border_warning_delay", "set_border_warning_distance",
            "set_camera", "set_chunk_cache_center", "set_chunk_cache_radius",
            "set_default_spawn_position", "set_display_objective",
            "set_entity_data", "set_entity_link", "set_entity_motion",
            "set_equipment", "set_experience", "set_health", "set_held_slot",
            "set_objective", "set_passengers", "set_player_team", "set_score",
            "set_simulation_distance", "set_subtitle_text", "set_time",
            "set_title_text", "set_titles_animation",
            "sound_entity", "sound", "start_configuration", "stop_sound",
            "system_chat", "tab_list", "tag_query", "take_item_entity", "teleport_entity",
            "test_instance_block_status",
            "update_advancements", "update_attributes", "update_mob_effect", "update_recipes",
            "waypoint",
            "reset_score", "ticking_state", "ticking_step",
            "set_cursor_item", "set_player_inventory",
            // C2S packets
            "accept_teleportation", "block_entity_tag_query",
            "bundle_item_selected", "change_game_mode",
            "chat_ack", "chat_command", "chat_command_signed", "chat", "chat_session_update",
            "chunk_batch_received", "client_command", "client_tick_end",
            "command_suggestion", "configuration_acknowledged",
            "container_button_click", "container_click", "container_slot_state_changed",
            "debug_sample_subscription",
            "edit_book", "entity_tag_query", "interact", "jigsaw_generate",
            "lock_difficulty",
            "move_player_pos", "move_player_pos_rot", "move_player_rot", "move_player_status_only",
            "paddle_boat", "pick_item_from_block", "pick_item_from_entity",
            "place_recipe", "player_action", "player_command", "player_input", "player_loaded",
            "recipe_book_change_settings", "recipe_book_seen_recipe",
            "rename_item", "seen_advancements", "select_trade",
            "set_beacon", "set_carried_item", "set_command_block", "set_command_minecart",
            "set_creative_mode_slot", "set_jigsaw_block", "set_structure_block",
            "set_test_block", "sign_update", "swing", "teleport_to_entity",
            "test_instance_block_action",
            "use_item_on", "use_item"
    );
    public static final List<String> PAYLOADS = java.util.stream.Stream.of(
        "neb:ack", "neb:block_batch", "neb:chunk_cache_manifest", "neb:chunk_cache_update", "neb:chunk_hash", "neb:chunk_request", "neb:chunk_v2",
        "neb:dictionary_sync", "neb:index_sync", "neb:light_batch", "neb:light_request", "neb:packet_aggregation_packet",
        "neb:paper_handshake", "neb:stat_query", "neb:stat_resp")
        .sorted().toList();
    private final List<String> namespaces = new ArrayList<>(List.of(""));
    private final List<List<String>> paths = new ArrayList<>(List.of(new ArrayList<>()));
    private final Map<String, int[]> encode = new HashMap<>();
    public NebIndex() {
        VANILLA_PATHS.forEach(path -> add("minecraft:" + path));
        PAYLOADS.forEach(this::add);
    }
    private void add(String type) {
        if (encode.containsKey(type)) return;
        int colon = type.indexOf(':'); String ns = type.substring(0, colon), path = type.substring(colon + 1);
        int index = namespaces.indexOf(ns);
        if (index < 0) { index = namespaces.size(); namespaces.add(ns); paths.add(new ArrayList<>()); }
        int p = paths.get(index).size(); paths.get(index).add(path); encode.put(type, new int[]{index, p});
    }
    public void write(FriendlyByteBuf out, String type) {
        int[] index = encode.get(type);
        if (index == null) { out.writeVarInt(0); out.writeUtf(type, 256); }
        else { out.writeVarInt(index[0]); out.writeVarInt(index[1]); }
    }
    public String read(FriendlyByteBuf in) {
        int namespace = in.readVarInt();
        if (namespace == 0) return in.readUtf(256);
        int path = in.readVarInt();
        if (namespace < 1 || namespace >= namespaces.size() || path < 0 || path >= paths.get(namespace).size())
            throw new DecoderException("Invalid NEB packet index");
        return namespaces.get(namespace) + ":" + paths.get(namespace).get(path);
    }
}
