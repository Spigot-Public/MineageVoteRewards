# MineageVoteRewards

Configurable vote rewards, leaderboards, and reward queues for Minecraft 1.8.8.

## Supports

- Spigot 1.8.8 and Java 8 bytecode.
- Requires NuVotifier, which Bukkit registers as `Votifier`.
- Optional PlaceholderAPI integration exposes `%mineagevoterewards_votes%`.
- Stores vote totals and queued rewards in SQLite or MySQL.

## Features

- Configure base rewards for each site, with optional lucky, permission-based, and cumulative rewards.
- Configure delivery for online and offline voters, blocked worlds, vote reminders, and player-facing vote and leaderboard messages.
- Store incoming votes on disk before writing them to the database. Deduplicate votes within the configured window and resume pending delivery after a restart.
- Inspect queued rewards and handle individual commands that are unavailable or have uncertain delivery status.
- Customize command usage and administrative feedback through `lang.yml`.

## Building from source

Run `./build.sh` with JDK 8 and Maven. The script verifies the official NuVotifier 2.7.3 build dependency before installing it to the local Maven repository. The build resolves the Spigot and PlaceholderAPI APIs from their published repositories.

- `plugin/target/MineageVoteRewards.jar` goes in `plugins/`. It installs its bundled `MineageVoteRewards-Expansion.jar` into `plugins/PlaceholderAPI/expansions/` on startup when PlaceholderAPI is installed.
- The expansion provides `%mineagevoterewards_votes%`. The build also produces `expansion/target/MineageVoteRewards-Expansion.jar`.

You can set `NUVOTIFIER_JAR` to an existing copy of the official 2.7.3 JAR. It must pass the same checksum verification.

## Installation and upgrades

On startup, the plugin backs up changed copies of its expansion before replacement and archives recognized copies with older filenames in `plugins/MineageVoteRewards/expansion-backups/`. An existing GAListener installation keeps its expansion. Servers that hot-load plugins should restart for the updated expansion to load.

Install NuVotifier and place `MineageVoteRewards.jar` in `plugins/` before starting the server. When upgrading, stop the server to replace the plugin JAR and back up the existing database. Keep the `plugins/MineageVoteRewards/` folder and its config. The first start imports legacy `GALTotals` and `GALQueue` into dedicated tables in the configured database, using the same prefix. Legacy tables are retained. When SQLite has multiple historical totals for the same capitalization-insensitive username, migration keeps the highest score and the latest known vote time. Legacy queued votes are counted once during import because the older version counted them on delivery. The upgraded plugin records new votes when storage accepts them, even when their rewards are waiting for login.

The plugin saves incoming votes to `vote-inbox/` before sending them to SQL. Back up that folder with the database. A restart during an outage preserves the inbox and resumes writing when the configured database is available again. Inbox entries stay associated with their original database. Votes are deduplicated within the configured window even after a restart. When a total is already at the integer limit, the base and applicable lucky rewards can still run. The total stays capped and its last milestone does not repeat.

During an upgrade, the plugin adds a nullable `action_token` column to the queue. An interrupted action stays pending until you check the outcome and choose `resolve`. Stop all servers that share the queue before upgrading them together. For a message-only reward, the message is a tracked action and waits for a recipient even if offline commands are allowed or an administrator uses `forcequeue`.

An invalid config reload keeps the current settings. Check the console for misspelled settings, duplicate message keys, or invalid values. If votes arrive during a database change, let the original inbox drain before retrying the reload. A pending command for one database cannot reset a different database. An invalid or unavailable database is reported in the console. For MySQL, the configured account needs permission to create and write tables and to alter the queue table during an upgrade. If the named database does not exist, create it first or grant the account permission to create it.

## Commands

| **Command** | **Description** |
| --- | --- |
| `/vote` | Show voting information when `settings.votecommand` is enabled. |
| `/votetop`, `/topvotes` | Show the top ten voters. Requires `mineagevoterewards.top` or admin access. |
| `/rewards` | Show cumulative reward milestones when `settings.rewardcommand` and `settings.cumulative` are enabled. |
| `/fakevote <player> [service] [lucky-number]` | Submit a test vote for a known player, with an optional service and configured lucky reward. Requires admin access. |
| `/mineagevoterewards` | Show the administrative command usage. |
| `/mineagevoterewards reload` | Reload the configuration and language settings. |
| `/mineagevoterewards votes <player>` | Show a known player's vote total. |
| `/mineagevoterewards total <player> <total>` | Set a known player's vote total to a nonnegative whole number. |
| `/mineagevoterewards top [count]` | Show the leaderboard with an optional entry count. |
| `/mineagevoterewards cleartotals` | Reset all vote totals. |
| `/mineagevoterewards clear <player>` | Clear the pending rewards for a known player. |
| `/mineagevoterewards clearqueue` | Clear pending rewards for all players. |
| `/mineagevoterewards forcequeue` | Attempt delivery of eligible pending rewards, including offline players and blocked worlds. |
| `/mineagevoterewards pending [page or player] [page]` | List pending rewards and their IDs, optionally filtered by player. |
| `/mineagevoterewards repair <id> replace <command>`, `/mineagevoterewards repair <id> skip` | Fix a reward that's stuck because one of its commands never ran. For example, replace an old crate command after renaming it. |
| `/mineagevoterewards resolve <id> retry`, `/mineagevoterewards resolve <id> skip` | Choose how to proceed when the plugin could not confirm delivery of a held command. |
| `/mineagevoterewards broadcast <message>` | Broadcast a formatted message to the server. |

## Permissions

| **Permission** | **Description** | **Default** |
| --- | --- | --- |
| `mineagevoterewards.admin` | Use the administrative commands and `/fakevote`. Also grants access to `/votetop`. | false in the descriptor, with explicit operator access in code |
| `mineagevoterewards.noremind` | Exclude the player from automatic vote reminders. | false |
| `mineagevoterewards.top` | Use the public leaderboard command and its alias. | everyone |
| `mineagevoterewards.<reward>` | Match a named entry in `perms`, such as `mineagevoterewards.double`. The first matching rule replaces the base reward for an online voter when permission voting is enabled. | configurable node |

## Placeholders

| PlaceholderAPI placeholder | Description |
| --- | --- |
| `%mineagevoterewards_votes%` | The player's stored vote total, including named offline players. Returns `0` when a named player has no tally and an empty value when player context or vote storage is unavailable. |

| Config placeholder | Where to use it | Description |
| --- | --- | --- |
| `{username}`, `{player}`, `{name}` | Reward commands, player messages, and broadcasts | The voting player's name. `{username}` also works in leaderboard rows. |
| `{votes}` | Reward templates and player vote or reminder messages | The player's accepted vote total. |
| `{service}`, `{servicename}`, `{SERVICE}` | Reward commands, player messages, and broadcasts | The service that sent the vote. |
| `{TOTAL}`, `{REWARD}` | `rewardformat` | The cumulative milestone and its configured reward description. |
| `{POSITION}`, `{username}`, `{TOTAL}` | `votetopformat` | The rank, ranked player's name, and ranked player's vote total. |
| `{GREEN}`, `{BOLD}`, `{RESET}`, `{STRIKE}` and other Bukkit color names | Configured player-facing text | Colors and text styles. |

| Language placeholder | Where to use it in `lang.yml` | Description |
| --- | --- | --- |
| `%usage%` | `IncorrectUsage` | The appropriate command syntax. |
| `{version}` | `reload.success` | The plugin version. |
| `{player}` | `clearqueue.player-success`, `clearqueue.player-empty`, `pending.entry` | The player whose queued rewards are being shown or cleared. |
| `{count}`, `{page}`, `{pages}` | `pending.header` | Result count, current page, and total pages. `pending.page-out-of-range` also supports `{pages}`. |
| `{id}`, `{status}` | `pending.entry` | The queued reward ID and formatted status. Repair and resolve feedback also accept the reward `{id}`. |
| `{action}` | `pending.status.*` | The queued command's position. |
| `{reason}` | Repair and resolve storage errors, `repair.invalid-plan` | The reason the operation failed. |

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
