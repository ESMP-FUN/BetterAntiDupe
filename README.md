<img width="1000" alt="Better Anti-Dupe" src="brand/bad-banner-animated.webp" />

# BetterAntiDupe

**Stops item duplication on Paper, Folia and Spigot servers, and tells you who tried.**

Most anti-cheat plugins focus on movement, reach and combat. BetterAntiDupe covers
the category they usually ignore: duped items that quietly inflate your server's
economy.

### At a glance

- **Blocks exploit machines and tracks valuable items** in a tamper-evident item
  ledger. It is not a combat or movement anti-cheat.
- **Safe watch-only default (`shadow_mode: true`).** Nothing is ever taken from a
  player until you turn on automatic removal. High-value items (diamond blocks,
  netherite, shulker boxes and shells, elytra, beacons, nether stars, enchanted
  golden apples, dragon eggs, heavy cores, maces, totems and tridents) are tracked
  out of the box, configurable in `materials.yml`.
- **Negligible TPS impact.** Database writes run in the background and periodic
  balance checks are staggered across ticks so gameplay stays smooth.

Items stack normally, including items handed out by shops, auction houses, orders
boards, crates, graves and kits.

## Install

1. Download `BetterAntiDupe-X.Y.Z.jar`. The same jar runs on Minecraft 1.21.x
   (Java 21+) and 26.x (Java 25+).
2. Drop it into `plugins/`.
3. Start the server. It creates its config and SQLite database using the server's
   built-in SQLite driver.

Join as an operator and run `/adp setup` to walk through the main settings one
question at a time (native Paper Dialogs on 1.21.7+, clickable chat buttons on
Spigot and older builds):

![The setup tour asking whether to only watch](docs/.gitbook/assets/tour-watch-only.png)

To confirm it is working, mine a diamond block in survival and run
`/adp ledger balance <your-name>`.

| | |
|---|---|
| **Server software** | Paper, Folia, Spigot, or a Paper-compatible fork (Purpur, Pufferfish, ...) |
| **Minecraft** | 1.21.0 - 1.21.11, 26.1 - 26.4.1 (Paper still marks its 26.4.1 builds as alpha) |
| **Java** | 21+ for 1.21.x, 25+ for 26.x |
| **External services** | None. Uses the server's built-in SQLite driver; Redis is optional for multi-server networks. |

## What it does

**Blocked outright** - rail, carpet, string (1.21-1.21.1), TNT, sand and gravel
portal dupers; ghost chest windows; hidden menus opened by cheat clients; chest
copies from blocked placements; bundle and action dupes after disconnecting; and
restart dupes. Every blocking switch is on by default and reloads live with
`/adp reload`.

**Caught by the item ledger** - carrying more than recorded (including inside
shulker boxes, bundles and 26.2+ sulfur cube buckets), faked owner marks, the same
dropped item picked up twice, picking up more than a block or frame dropped, small
dupes hidden in storage, extra items appearing inside chests, items routed through
hoppers, gaining items faster than allowed per minute, and solo players whose gains
are never witnessed.

**Built for staff and players** - six built-in languages (`en`, `pt_BR`, `es`, `de`,
`ru`, `pl`) plus `language: auto`, Discord/Telegram/Slack/generic webhook alerts,
client-side hiding of owner marks, clickable stash teleports, automatic marking of
plugin deliveries, and a Java API for other plugins.

Every ledger entry is hash-linked to the one before it, so editing the database
directly breaks the chain and `/adp ledger verify` shows exactly where.

The full list of checks and blocks is in the
[user guide](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches).

## Privacy

BetterAntiDupe reports usage statistics through FastStats. The reason is practical: the
plugin works quietly and the docs are thorough, so almost nobody opens a ticket -
which leaves no way to know which Minecraft versions are actually running it.
Knowing that is what makes it possible to fight duplication exploits for those
versions first, instead of guessing.

Sent: storage backend, which prevention toggles are on, tracked-material count,
language, and whether shadow mode, auto-delete and tag hiding are enabled. Also
sent, as running totals since the last report: detection counts grouped by check
type, severity and item; items removed by enforcement, by item; and duper
contraptions blocked by type - aggregate counts only.

FastStats adds some basics about the server: how many players are online,
whether it runs in online mode, the server software, the Minecraft, Java and
plugin versions, the operating system and the number of processor cores. It also
sends a random ID made on your own server, so that one server is not counted
twice.

Never sent in the statistics: server addresses or names, player names or UUIDs,
coordinates, or ledger contents.

Turn statistics off with `metrics.enabled: false`.

Error reporting rides along by default: when the plugin hits an error it sends a
stack trace, redacted first so anything resembling a password, token, id or home
folder is stripped. Turn it off with `metrics.error_reporting: false`.

Read the [privacy policy](https://esmp.fun/plugins/privacy.php).

## Documentation

The formatted guide (with callout boxes rendered cleanly) lives at
[esmp-fun.gitbook.io/plugins/better-anti-dupe](https://esmp-fun.gitbook.io/plugins/better-anti-dupe).
The same Markdown files are also browsable in **[docs/](docs/README.md)**.

- [Install it](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install)
- [Run the setup tour](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/setup-tour)
- [Your first alert](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/first-alert)
- [When an alert comes in](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/when-an-alert-comes-in)
- [Testing in-game](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/testing-in-game)
- [Troubleshooting](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/troubleshooting)
- [Developer API](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api)
- [Modrinth](https://modrinth.com/plugin/betterantidupe) | [GitHub Releases](https://github.com/ESMP-FUN/BetterAntiDupe/releases) | [Changelog](CHANGELOG.md)
- [Report a bug](https://github.com/ESMP-FUN/BetterAntiDupe/issues)
- [Report a dupe or security issue privately](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new), never in a public issue ([how it works](.github/SECURITY.md))

Main command is `/antidupe` (aliases `/adp`, `/betterantidupe`). Permissions are
under `antidupe.*` (avoid granting wildcards so opt-in bypass nodes stay off).

## License

ESMP Source-Available License - see [LICENSE](LICENSE).
