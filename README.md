# MineageVoteRewards

Vote rewards for Minecraft 1.8.8. Install NuVotifier before starting the server with MineageVoteRewards. The Bukkit dependency is named Votifier.

## Build

Run `./build.sh` with JDK 8 and Maven. The script verifies the official NuVotifier 2.7.3 build dependency before installing it to the local Maven repository. The build resolves the Spigot and PlaceholderAPI APIs from their published repositories.

- `plugin/target/MineageVoteRewards.jar` goes in `plugins/`. It installs its bundled `MineageVoteRewards-Expansion.jar` into `plugins/PlaceholderAPI/expansions/` on startup when PlaceholderAPI is installed.
- The expansion provides `%mineagevoterewards_votes%`. The build also produces `expansion/target/MineageVoteRewards-Expansion.jar`.

You can set `NUVOTIFIER_JAR` to an existing copy of the official 2.7.3 JAR. It must pass the same checksum verification.

## Upgrade

On startup, the plugin replaces an older installed copy of its expansion and archives recognized copies under previous filenames in `plugins/MineageVoteRewards/expansion-backups/`. An existing GAListener installation keeps its expansion. Servers that hot-load plugins should restart for the updated expansion to load.

Stop the server to replace the plugin JAR and back up the existing database. Keep the `plugins/MineageVoteRewards/` folder and its config. The first start imports legacy `GALTotals` and `GALQueue` into dedicated tables in the configured database, using the same prefix. Legacy tables are retained. When SQLite has multiple historical totals for the same capitalization-insensitive username, migration keeps the highest score and the latest known vote time. Legacy queued votes are counted once during import because the older version counted them on delivery. The upgraded plugin records new votes when storage accepts them, even when their rewards are waiting for login.

The plugin saves incoming votes to `vote-inbox/` before sending them to SQL. Back up that folder with the database. A restart during an outage preserves the inbox and resumes writing when the configured database is available again. Inbox entries stay associated with their original database. Votes are deduplicated within the configured window even after a restart. When a total is already at the integer limit, the base and applicable lucky rewards can still run. The total stays capped and its last milestone does not repeat.

An invalid config reload keeps the current settings. An invalid or unavailable database is reported in the console. For MySQL, the configured account needs permission to create and write tables. If the named database does not exist, create it first or grant the account permission to create it.

## Command messages

On startup, MineageVoteRewards creates `plugins/MineageVoteRewards/lang.yml` if the file is missing. The file controls usage, permissions, feedback for `pending`, `resolve`, and `repair`, and confirmations for reloading, resetting vote totals, and clearing all or one player's queued rewards.

Message text starts in white (`&f`) until it specifies a color. A nonempty `Prefix` is followed by a single space on feedback messages. Invalid player name feedback displays the `pending.invalid-player` value on its own. Usage lines take their formatting from `IncorrectUsage` and the configured command syntax. Keep `%usage%` in `IncorrectUsage` wherever the command syntax should appear.

Use `/mineagevoterewards reload` to apply edits. Missing keys use the bundled defaults. A malformed file at startup is reported in the console and the plugin uses bundled messages. A malformed file during reload leaves the last loaded messages active.

## Pending rewards

`/mineagevoterewards pending [page|player]` lists pending rewards and their IDs with interrupted or held actions first. Use `pending <player> <page>` to page through one player's results.

Commands that take a player name use an exact, case-insensitive match against local players or vote records. This includes offline players who have already joined and voters whose rewards are waiting for their first login. `/mineagevoterewards clear <player>` reports an empty queue separately from an unknown name.

Use `/mineagevoterewards repair` when a player’s vote was counted but their reward is stuck because one of its commands **never ran**. For example, if you renamed a crate command, an older queued reward could still be trying to run the old command.

Run `/mineagevoterewards repair <id> replace <command>` to replace that saved step, or `repair <id> skip` to skip it. Earlier completed commands stay recorded. If the command becomes available under its original name, `/mineagevoterewards forcequeue` can retry it. Force queue permits offline delivery and bypasses blocked worlds. Without force, logging out from a blocked world keeps the reward pending until the player is online in an allowed world. Lucky rewards also apply to offline deliveries. Keep `settings.onlineonly: true` for reward commands that require players to be online.

If a command throws during dispatch or the server stops before the database can record its completion, MineageVoteRewards holds that command. Check the receiving plugin's state before using `/mineagevoterewards resolve <id> retry` to run it again or `/mineagevoterewards resolve <id> skip` to continue past it. Some plugins report only that Bukkit dispatched their command, so MineageVoteRewards cannot independently verify the result of every third-party command.
