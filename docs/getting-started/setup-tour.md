# Run the setup tour

The tour asks you about the plugin's main settings one at a time, in plain
words, and saves each answer for you. It takes about two minutes, and most
answers work straight away with no restart (the finish screen tells you if a
restart-only setting like signed marks was changed).

You can skip it. The plugin already protects your server with its defaults,
and the tour never asks you to change anything.

## Step 1 - Start the tour

{% hint style="info" %}
**Run this in game, not from the console.** `/adp setup` needs a player account with `antidupe.admin` or `antidupe.admin.setup`. Every question is also a line in `config.yml`; the page for each topic names it.
{% endhint %}

The first time an operator joins after the install, a reminder shows in chat:

<figure><img src="../.gitbook/assets/tour-reminder.png" alt="The chat reminder 'New to BetterAntiDupe? ...' with the green [Start /adp setup] button"><figcaption></figcaption></figure>

Click **[Start /adp setup]**, **[Don't remind me]** (runs `/adp setup dismiss`), or type:

```
/adp setup
```

A window opens over the game with the first question, the language for the
plugin's messages:

<figure><img src="../.gitbook/assets/tour-language.png" alt="The tour window on question 1 of 10, a short welcome and 'Which language should messages use?'"><figcaption></figcaption></figure>

Click yours, or leave it on **English**. **Player's language** shows each player
the language their own game is set to.

Every question looks the same:

* **The top line** shows where you are. The tour has up to 14 questions (10 when Watch-only stays **On**, because the 4 auto-removal follow-up questions are skipped automatically).
* **The yellow line** is the question, with what each answer does underneath.
* **Currently** shows what the setting is right now.
* **Turn on** and **Turn off**, or a row of choices, save your answer and go to
  the next question.
* **Skip** goes on without changing anything, and **Back** goes back one.
* **Pause** (or pressing **Escape** in a Paper Dialog) saves your place and prints a clickable **[Resume tour]** button in chat. `/adp setup continue` resumes too. **Stop** ends the tour.

{% hint style="info" %}
**On Spigot, or Paper or Folia older than Minecraft 1.21.7?** The game has no such
windows there, so the tour runs in chat instead, with the same questions and
the same buttons as clickable text.
{% endhint %}

## Step 2 - Watch first

Question 2 decides whether the plugin ever takes items off a player.

**Only watch, never take items back?** Click **Turn on**. The plugin records
and alerts you, and never removes anything.

<figure><img src="../.gitbook/assets/tour-watch-only.png" alt="Question 2 of 10, 'Only watch, never take items back?', Currently: On"><figcaption></figcaption></figure>

With **Turn on**, the tour skips the 4 questions about automatic removal: take items back automatically, how sure the plugin must be, how many items at once, and whether the player is told.

{% hint style="success" %}
**That is the safe start.** Watch the alerts for a week or two. Once you trust
what they find, run the tour again and click **Turn off** here. [Watch only, or take dupes
back](watch-or-remove.md) explains both switches.
{% endhint %}

With **Turn off**, the next question is **Take duped items back automatically?**

<figure><img src="../.gitbook/assets/tour-take-back.png" alt="Question 3 of 14, 'Take duped items back automatically?', Currently: Off"><figcaption></figcaption></figure>

## Step 3 - Sensitivity and alert channels

The next questions cover balance-check sensitivity and alerts in Discord, Telegram or Slack:

* **How sensitive should balance checks be?** **Balanced (50)** suits most servers. Higher alerts on smaller unexplained amounts and reloads live.
* **Connect a Discord alert webhook?** In the windows on Paper and Folia 1.21.7 or newer, you can paste a Discord webhook URL right into the input box (it is checked first and never written to your server logs). It is saved in `config.yml`, so keep that file private. In chat mode, it points you to `config.yml` so secrets stay out of chat logs. Leave blank to skip.

<figure><img src="../.gitbook/assets/tour-webhook.png" alt="Question 4 of 10, 'Connect a Discord alert webhook?', with a box to paste the address into"><figcaption></figcaption></figure>

<figure><img src="../.gitbook/assets/tour-alert-level.png" alt="Question 5 of 10, 'Which alerts go to Discord, Telegram or Slack?', four choice buttons"><figcaption></figcaption></figure>

* **Which alerts go to Discord, Telegram or Slack?** **Serious ones** (`HIGH`, the default) is a good start so small wobbles do not flood your channel. Pick **Medium and up** if you also want clearer minor surpluses sent there. Admins in game still see every alert.
* **How long between repeat alerts?** The default, **30 seconds**, already
  stops one incident from becoming fifty messages. **Skip** it.

Have no channel set up yet? Your answers wait until you do.
[Alerts in Discord, Telegram or Slack](../using-it/alerts-outside-the-game.md)
shows how.

## Step 4 - Creative mode and signed marks

Items can be made out of nothing in creative mode, so the plugin needs to know
how to treat someone who switches back to survival:

<figure><img src="../.gitbook/assets/tour-creative.png" alt="Question 7 of 10, 'What happens when someone leaves creative mode?', two choice buttons"><figcaption></figcaption></figure>

* **Only note it down** suits a server where staff build in creative.
* **Also alert staff** warns you when someone comes back with more of a watched
  item than before. Pick it when only a few trusted people use creative.

After creative mode, the tour asks about **Cryptographically sign item owner marks?** (`ownership.signed_marks`, recommended **On**; changing this needs a server restart).

## Step 5 - Finish

The last two steps cover **Close open menus when the server stops?** (click **Turn on**; stops one kind of restart dupe and costs nothing) and a read-only **Storage & tracked items overview** showing your active storage backend and tracked item count.

The tour ends with a short "All done!" window with a **[Send a test alert]** button (runs `/adp test alert`) and **Done**. If you changed a restart-only setting such as signed marks, the finish screen reminds you to restart. Run `/adp setup` again any time to change an answer.

<figure><img src="../.gitbook/assets/tour-done.png" alt="The 'Setup complete' window with 'All done!' and the [Send a test alert] button"><figcaption></figcaption></figure>

Next: [Your first alert](first-alert.md).
