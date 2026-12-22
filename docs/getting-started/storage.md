# More than one server: share records

**One server?** You are already done. The plugin keeps its records in a file called `ledger.db` and needs nothing else. Skip this page.

**Several servers behind BungeeCord or Velocity?** Read on. When players carry items from one server to another, every server needs to see the same records. Otherwise a diamond block duped on Survival-1 and carried to Survival-2 looks brand new when it arrives. Redis is how the servers share.

* **When you need Redis:** if your servers share player inventories (through a plugin such as HuskSync or MySQLPlayerDataBridge), point all of them at one shared Redis. If each server has completely separate inventories and players never carry items between them, each server can stay on its own `SQLITE` file (or use its own `redis.database` / `redis.key_prefix`).
* **Confirmed dupers are synced across Redis:** `/adp ledger confirm` verdicts are persisted in the active database (SQLite or Redis) and mirrored in `confirmed-dupers.txt`. On Redis networks with `redis.pubsub_sync: true`, alerts, suspicion verdicts, and signing-key rotations sync across servers in real time.

## 1. Have a Redis running

Your host may offer one, or you can run your own. Note its address, port and password. If it has no password yet, set one first.

## 2. Point every server at it

{% hint style="warning" %}
**Keep Redis private and locked down.** BetterAntiDupe stores all player item records **and** the shared `mark-signing.key` secret in Redis. Always set a strong password (and `username` if your Redis uses ACL logins). Never expose port `6379` to the public internet: bind Redis to a private interface and firewall it to your game server IPs only. Set `tls: true` whenever Redis runs on another machine or hosted service (or route traffic over a private VLAN, WireGuard or SSH tunnel if your Redis does not serve TLS directly). Keep `config.yml` private once your password is in it.
{% endhint %}

In `config.yml` on **every** server, find `[Part 3]` and change these lines:

```yaml
storage:
  backend: REDIS

redis:
  host: "10.0.0.5"
  port: 6379
  database: 1
  password: "REPLACE-WITH-STRONG-PASSWORD"
  # tls: true   # turn on when Redis runs on another machine and accepts encrypted connections
  timeout: 10
```

Use the same `host`, `port` and `database` on all of them. `database` is just a number that keeps these records apart from anything else on that Redis. `redis.timeout` (default `10` seconds) sets how long to wait before giving up on a stalled Redis command, so an unreachable Redis cannot hang the server.

* **Redis Cluster caveat:** standalone Redis and Redis Sentinel support numbered databases like `database: 1`. Redis Cluster only supports `database: 0`; if you use Redis Cluster and share it with another app, set `database: 0` and set a `redis.key_prefix` (for example `"adp"`) on every server.
* **Single-server SQLite filename:** on one server using `backend: SQLITE`, the records file defaults to `storage.sqlite_ledger_file: "ledger.db"` inside `plugins/BetterAntiDupe/`. Run `/adp backup [file]` to save a consistent live backup under `backups/` without stopping the server. It holds the records only, so keep a private copy of `mark-signing.key` with it.
* **Optional history retention:** set `storage.retention_days` above `0` to prune entries older than that many days behind a hash-chain checkpoint so verification stays valid. With `storage.archive_pruned: true` (default), pruned entries are written to compressed JSONL files under `archives/` before deletion.
* **Live Redis Pub/Sub sync:** `redis.pubsub_sync` (default `true`) broadcasts alerts, suspicion verdict updates, and signing-key updates across connected servers in real time.

<details>

<summary>Redis on another machine, or a hosted Redis</summary>

Give Redis a password, and set `tls: true` if it accepts encrypted connections (most hosted Redis services do). That keeps the password and the item records from crossing the network as plain text. If your host gave you a username as well as a password, put it in `username`. On your own Redis 6 or newer, a separate user just for this plugin is safer than `default`.

```yaml
redis:
  host: "redis.example.com"
  port: 6380
  database: 1
  password: "the-password-your-host-gave-you"
  username: "default"
  tls: true
```

</details>

## 3. Restart each server

The console says it connected. If it could not reach Redis, the console says `started in DEGRADED MODE: item tracking is OFF`: dupe machines are still blocked, but nothing is recorded until you fix it and restart. See [Troubleshooting](../help/troubleshooting.md).

{% hint style="warning" %}
**Switching does not bring your old records along.** Records already in `ledger.db` stay there. Players simply start fresh in Redis, which is harmless: anything they already own is counted the first time they are checked.
{% endhint %}

## 4. Verify across two servers

1. Check the startup console log on both servers to confirm each one connected to Redis without errors.
2. On Server A in survival mode, mine a tracked item such as a diamond block and pick it up.
3. Run `/adp ledger balance <your name>` on Server A and confirm it shows `DIAMOND_BLOCK: 1`.
4. Switch to Server B carrying that diamond block, then run `/adp ledger balance <your name>` and confirm it still shows `DIAMOND_BLOCK: 1`.
5. Run `/adp ledger reconcile <your name>` on Server B and confirm it reports no discrepancies.

## Size, signing keys and Redis requirements

* **SQLite (`ledger.db`)** uses roughly 0.5 to 1 KB of disk per recorded item movement. Local disk gives the best speed; on network mounts where the fast mode is unavailable, the plugin switches to a slower safe mode on its own.
* **Redis** uses roughly 1 to 2 KB of memory per recorded item movement. Every Redis server used for BetterAntiDupe should have:
  1. **Persistence turned on** (AOF or RDB) so records survive a Redis restart.
  2. **`maxmemory-policy noeviction`** so Redis never deletes item records or the shared signing key when memory fills up.
  3. **Synced clocks (NTP)** on every Minecraft server pointing at Redis, so recent-acquisition rate checks match across servers.
* **Sharing one Redis database with another app?** Set `redis.key_prefix` (for example `"adp"`) on every server so keys cannot collide. Leave it empty to keep the default key names.
* **Signing key sync:** servers sharing Redis share `mark-signing.key` automatically (update all of them together when upgrading across mark-format changes). If you share items between servers *without* Redis, copy `plugins/BetterAntiDupe/mark-signing.key` over SFTP or SCP with owner-only file permissions (`chmod 600`) to each server and restart.

<details>

<summary>What about MEMORY?</summary>

`backend: MEMORY` keeps records in memory only and throws them away on every restart. It is for testing the plugin on a throwaway server. Never use it on a server people play on, because after each restart the plugin has no idea what anyone owns.

</details>

Next: [Testing in-game](../help/testing-in-game.md).
