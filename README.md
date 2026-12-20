# TV Agent

An open, model-neutral **coupling module** between any AI agent and any Android TV.

The TV belongs to its owner. A small frozen agent app is installed on the TV once;
everything else — device profiling, UX adaptation, features — lives on the server
and evolves there. Any agent (any model, any vendor) can drive the TV through one
simple HTTP/WebSocket protocol: no ecosystem lock-in, no app-store updates, no
vendor permission required.

## How it works

```
   AI agent  ──HTTP──▶  Relay (server)  ──WebSocket──▶  TV Agent app ──▶ Android TV
   (any model)          registry, auth,                frozen client:
                        profiles, updates              primitives only
```

- **Agent app** (`agent/`) — a small Java/Android TV client. It connects out to the
  relay, reports raw device facts about itself, and executes a fixed set of
  primitives: launch apps, keys, volume, a built-in HLS player, UI navigation by
  element names, screenshots. The client contract is frozen; growth is additive.
- **Relay** (`relay/`) — a Python/aiohttp server: device registry, per-device
  tokens, API-key auth (master + revocable guest keys), command routing,
  screenshot store, server-pushed agent updates (hash-checked; the owner presses
  Install once — that is Android's honest boundary without root).
- **Protocol** — see [relay/PROTOCOL.md](relay/PROTOCOL.md). Model-neutral by
  design: the connector on the agent side is a replaceable adapter.

## Design principles

- **Connector + gateway, nothing more.** Vendors will never open their TVs to
  outside labs — and they don't need to: the owner installs their own file.
- **The client is a thin loader.** It inspects the device and reports facts;
  the server builds the per-device profile and decides the payload.
- **Updates are server events, not store events.** There are no versions from
  the user's point of view — only the current state of the server.
- **Functionality = server-delivered modules.** The core stays minimal and
  frozen; the owner chooses which modules their TV gets.
- **The result is the metric.** Different agents will solve the same task by
  different routes; the protocol fixes the destination and the primitives,
  never the route.

Full design notes: [DESIGN-tv-agent.md](DESIGN-tv-agent.md).
Server-side streaming (e.g. showing a server desktop on the TV):
[STREAMING.md](STREAMING.md).

## Status

Live-proven on a TCL Smart TV Pro (Android 11): remote control, self-update,
built-in player, UI navigation and screenshots; a second, independent agent
connected with only a written brief and drove a third-party app end-to-end
on its first attempt.

Agent source version **0.3.0** adds an owner-controlled [module catalog](agent/MODULES.md).
The agent reports device facts and supported module types. The relay filters
[module offers](relay/modules.json) for that device. The owner chooses locally
in **TV Agent → Модули**. Home and the player use the same registry. Each
optional app shelf has its own ID and revision. New shelves and compatible
settings travel as data over WSS, with no second app or APK replacement.
New native capabilities still require a signed agent update. The [protocol](relay/PROTOCOL.md)
describes the local-only module switches and the relay rollout.

The TV's experience
file (`knowledge.md`) lives on the TV itself, inside the agent app —
agents read it before driving the device and append what they learn;
for guarded devices the relay enforces the read as a technical
condition of control (HTTP 428 without a session), for master and
guest keys alike.

## Modules and EnterCord Home

The agent core is frozen and product-ignorant; every product surface
is a **module** behind the contract in `agent/MODULES.md` — its own
action namespace, its own persisted state, server-pushed DATA (never
code), disable-able by the owner at any time. Module №1 is the
built-in player; module №2 is **EnterCord Home**
(`agent/app/src/main/java/org/tvagent/modules/home/`), a launcher
with a live-clock header, continue-watching and pinned rows, a full
app grid with real icons and an unmissable focus highlight.

On the reference device (TCL 85C735, Google TV / Android 11) the
physical Home button is taken systemically, with no ADB, no default
record and no role grant: the window manager broadcasts
`ACTION_CLOSE_SYSTEM_DIALOGS` with reason `homekey` as part of the
Home press, before the stock launcher starts, and the module starts
its home screen from inside that sequence. The full measured story —
role held but ignored by the button pipeline, the stock launcher's
app page reporting "no defaults set", the key-interception and
bounce fallbacks — is in the module's source comments.

## Layout

- `agent/` — Android TV client (Java, Gradle; `build-manual.sh` — clean build,
  `build-tv1.sh` — build preconfigured for a specific device from a local,
  uncommitted env file).
- `relay/` — relay server and the open protocol specification.

Device tokens, API keys and signing keys are never committed; they are
injected at build/deploy time.
