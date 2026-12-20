# Reporting a dupe or a security problem

Found a way to duplicate items that BetterAntiDupe does not catch, a way around one of its protections, or a security problem in the plugin? Please report it privately, not in a public issue. A public report hands the trick to every server running the plugin before a fix is out.

## How to report

1. Open [Report a vulnerability](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new) on this repository. You need a GitHub account.
2. Describe what you found:
   * what a player does, step by step, and what they end up with,
   * your server software and version, the plugin version, and the storage you use (SQLite or Redis),
   * any console lines that appeared, with passwords, webhook links and IP addresses removed.
3. Send it. Only you and the maintainers can see it.

You get a reply in the report itself. Once a fix is released, the report can be made public, with credit to you if you want it.

## What to report here

* Item dupes the plugin misses, or misses only on some server versions.
* Ways to make the plugin forget, wash or fake who owns an item.
* Anything that leaks a server's secrets, such as the mark signing key or database passwords.
* Ways to get admin powers through the plugin without its permissions.

Plain bugs, false alarms and feature ideas are welcome as [public issues](https://github.com/ESMP-FUN/BetterAntiDupe/issues).

## Supported versions

Fixes go into the newest release. Please check that the problem still happens on it before you report.
