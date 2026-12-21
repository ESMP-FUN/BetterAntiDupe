# More than one server: share records

**One server?** You are already done. The plugin keeps its records in a file called `ledger.db` and needs nothing else. Skip this page.

**Several servers behind BungeeCord or Velocity?** Read on. Players carry items from one server to another, so every server needs to see the same records. Otherwise a diamond duped on your survival server and carried to creative looks brand new when it arrives. Redis is how the servers share.

## 1. Have a Redis running

Your host may offer one, or you can run your own. Note its address, port and password if it has one.

## 2. Point every server at it

In `config.yml` on **every** server, find `[Part 3]` and change these lines:

```yaml
storage:
  backend: REDIS

redis:
  host: "10.0.0.5"
  port: 6379
  database: 1
  password: ""
```

Use the same `host`, `port` and `database` on all of them. `database` is just a number that keeps these records apart from anything else on that Redis.

<details>

<summary>Redis on another machine, or a hosted Redis</summary>

Give Redis a password, and set `tls: true` if it accepts encrypted connections (most hosted Redis services do). That keeps the password and the item records from crossing the network as plain text. If your host gave you a username as well as a password, put it in `username`.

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

The console says it connected. If it could not reach Redis, the plugin does not start and the console says so. See [Troubleshooting](../help/troubleshooting.md).

{% hint style="warning" %}
**Switching does not bring your old records along.** Records already in `ledger.db` stay there. Players simply start fresh in Redis, which is harmless: anything they already own is counted the first time they are checked.
{% endhint %}

## Size and Redis requirements

* **SQLite (`ledger.db`)** uses roughly 0.5 to 1 KB of disk per recorded item movement. Local disk gives the best speed; on network mounts where the fast mode is unavailable, the plugin switches to a slower safe mode on its own.
* **Redis** uses roughly 1 to 2 KB of memory per recorded item movement. Every Redis server used for BetterAntiDupe should have:
  1. **Persistence turned on** (AOF or RDB) so records survive a Redis restart.
  2. **`maxmemory-policy noeviction`** so Redis never deletes item records or the shared signing key when memory fills up.
  3. **Synced clocks (NTP)** on every Minecraft server pointing at Redis, so recent-acquisition rate checks match across servers.
* **Sharing one Redis database with another app?** Set `redis.key_prefix` (for example `"adp"`) on every server so keys cannot collide. Leave it empty to keep the default key names.

<details>

<summary>What about MEMORY?</summary>

`backend: MEMORY` keeps records in memory only and throws them away on every restart. It is for testing the plugin on a throwaway server. Never use it on a server people play on, because after each restart the plugin has no idea what anyone owns.

</details>

Next: [Testing in-game](../help/testing-in-game.md).
