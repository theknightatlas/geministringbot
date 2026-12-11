# Gemini String Bot v1.2.0 (Minecraft 1.21.11 Fabric)

## What's New in v1.2.0
- **Exact booth-front alignment (no trading through blocks):** Computes the exact hallway tile directly in front of each Fisherman's barrel/window (~2.0 blocks away) and only clicks when your crosshair is directly locked onto the villager.
- **Fixed post-refill villager freeze:** Walking back from the chests now aligns to the booth-front tile instead of stopping >3.0 blocks away in the chest lane; selects a safe hotbar tool/empty slot (never string/torches/food) and waits cleanly for server trade-slot updates.
- **Fixed emerald block crafting:** Slowed crafting clicks to 5 ticks (250ms) so multiplayer servers don't drop/rate-limit the 3rd stack, added automatic desync detection/reopen recovery, and guaranteed an open overflow slot during string refills.
- **Added `/stringbot reset`:** Stops the bot, releases all keys, closes any open GUI, clears all villager cooldown timers and empty-chest flags, and rescans the hall so you can cleanly restart once villagers refresh.

## Commands
- `/stringbot start` — Scan hallway and start trading
- `/stringbot stop` — Stop immediately
- `/stringbot reset` — Full state & timer reset + rescan
- `/stringbot status` — Show ready villagers, next restock countdown, inventory counts, and trades
- `/stringbot rescan` — Re-scan chests, crafting table, and fishermen
