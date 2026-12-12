# Maraview SCADA Server — roadmap note

Status: **planning note, nothing here is built yet.** It records what a proper SCADA server will have to do,
so that today's Maraview / Web HMI work does not paint us into a corner.

## Why a server at all

Today there are two runtimes and neither can do the following:

| Runtime | What it is | Hard limits |
|---|---|---|
| Maraview desktop (Operator mode) | Swing app polling the PLC over MaraProt | exists only while the app is open; one operator |
| Web HMI on the PLC | one gzipped page in flash sector 7 (≤ 128 KiB − 16 B), polls `POST /api/mara` | the PLC answers one request at a time; trend history lives **only in the browser tab** and is lost on reload; no users, no audit trail |

A server sits between the PLCs and every client and removes those limits.

## Requirements (what the server must do)

1. **Data logging / historian**
   - Continuous sampling of selected tags independent of any open client.
   - Per-tag logging rules: on change / deadband, fixed interval, on trigger tag, min–max–avg aggregation.
   - Long-term storage with retention + down-sampling (raw → 1 min → 1 h), compact on disk.
   - Query API for trends (range, resolution), CSV/Excel export, and gap markers when a PLC was offline.
2. **Logging operators** (the "data logging operators" idea)
   - Decide where the *operator* lives: a Maraflow block in the PLC program (e.g. `LogValue`, `LogEvent`,
     `LogTrigger`) that tells the server *what* and *when* to log, versus server-side rules configured in Maraview.
     Preferred direction: **configuration in the Maraview project, executed by the server**, with an optional PLC
     block only for event-triggered logging that needs PLC-side timing.
   - Whatever it is, a logged value needs: tag, interval/trigger, deadband, retention, unit, display decimals.
3. **Alarms & events**
   - Server-side alarm engine (limits already exist per tag: HH/H/L/LL/fault), acknowledgement, shelving,
     priorities, alarm history, and an operator-action event log (who changed which setpoint, when, from where).
4. **Users & security**
   - Real accounts and roles (viewer / operator / engineer / admin) instead of the single PLC PIN.
   - TLS, session handling, write permission per tag or per screen, audit of every write.
5. **Many clients, one poll**
   - The server polls each PLC once and fans values out (WebSocket/SSE) to any number of browsers and desktop
     clients. PLCs are no longer loaded by the number of viewers.
6. **Hosting the HMI**
   - Serve the same screens as today's Web HMI without the 128 KiB limit: images, more screens, richer widgets.
   - Project deployment: Maraview uploads the `.msl` project (or its compiled web form) to the server.
7. **Multiple PLCs / protocols**
   - Tags from several PLCs (MaraProt today), later Modbus TCP/RTU devices and others, under one tag namespace.
8. **Reporting & notifications** (later)
   - Scheduled reports, e-mail/SMS/push on alarms, shift logs.

## What exists today that the server should reuse

- **Tag model** (`ScadaTag`, alarm limits, units) — the server needs the same definitions.
- **MaraProt client** (`maraprot-core`) — the server polls PLCs with it; keep the one-request-at-a-time and
  slot-batch (49 slots) behaviour in mind.
- **`TextTemplate`** — text like `Temp {{ SHT40.Tmp | 1, unit }}` is compiled by one Java class, so the server
  and the desktop produce identical strings.
- **`WidgetStyle`** — widget appearance is plain symbol properties (colours, font, decimals, states), no file
  format change; a server-side or browser renderer reads the same keys.
- **Web HMI exporter** — already turns a screen into SVG + a binding table (`HMI.bind`, `HMI.tags`); a server
  can serve the same bindings and swap the transport from `POST /api/mara` to a server stream.

## Design rules for current work (so the server fits later)

- Bind widgets to **tag names**, never to slot numbers; slots are an export-time detail of one PLC program.
- Keep number formatting (decimals, unit) as **properties of the widget or tag**, not hard-coded in a renderer.
- Do not add more state that lives only in the browser (the trend history is the one existing exception —
  it should become a query against the historian).
- Treat every write as an auditable event: tag, old value, new value, user, source.
- Keep the PLC-hosted page working on its own: the server is an upgrade, not a dependency, for small installs.

## Rough phasing

1. **Historian MVP** — sampler + time-series store + trend query API; Web HMI `TrendChart` reads history from it.
2. **Alarm/event log** — persistent alarms, ack, operator-action audit.
3. **Users/roles + TLS**, then **fan-out** (WebSocket) for many clients.
4. **Project hosting** and richer screens (no flash limit).
5. Extra protocols, reports, notifications.

## Open questions

- Storage engine: embedded (SQLite / a purpose-built time-series file / DuckDB) vs. an external TSDB.
- Where logging operators are configured (Maraview project vs. a Maraflow block) — see requirement 2.
- Single binary on a small Linux box / Raspberry Pi vs. a service on a Windows server.
- Licensing and how a server instance is tied to a customer project.
