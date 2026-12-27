<div align="center">

<img src="assets/logo.png" alt="PV Plant Monitor logo" width="112">

# PV Plant Monitor

**Automated monitoring for utility-scale solar plants: data extraction, fault analysis, a live dashboard, alerts and a native Android app.**

![Python](https://img.shields.io/badge/Python-3.10%2B-3776AB?logo=python&logoColor=white)
![FastAPI](https://img.shields.io/badge/FastAPI-dashboard-009688?logo=fastapi&logoColor=white)
![SQLite](https://img.shields.io/badge/SQLite-WAL-003B57?logo=sqlite&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![Status](https://img.shields.io/badge/status-running%20in%20production-2ea44f)
![License](https://img.shields.io/badge/license-PolyForm%20Noncommercial%201.0.0-blue)

</div>

---

## What it is

PV Plant Monitor watches two photovoltaic plants in production: a 12.6 MWp plant with single-axis trackers
(36 inverters, 370 trackers, 808 strings) and a 7.3 MWp plant (20 inverters, 367 strings).
In this copy they are called `plant1` and `plant2`; the names people see are set in `.env`.

It reads the plants' data from the meteocontrol VCOM portal and from on-site equipment, stores it locally,
decides what is a real fault and what is normal behaviour, and tells the operator through a web dashboard,
Telegram and phone notifications.

> [!NOTE]
> This is the public copy of a private working repository. It contains the code only.
> Plant names, layouts, device serial numbers, string mappings, credentials and live addresses are not included,
> so it will not run as-is. See [What is not in this repository](#what-is-not-in-this-repository).

## Features

| Area | What it does |
|---|---|
| **Data extraction** | Logs into VCOM with Playwright about every 10 minutes and collects 7 metrics per inverter: PR, AC power, DC current, temperature, insulation resistance, irradiance and the grid power limit. |
| **Fallback source** | When VCOM has gaps, fills them from the on-site data logger and records which values came from where, so substituted data is shown differently. |
| **Fault analysis** | Detects low PR, high temperature, string loss, communication loss, inverter trips, MPPT mismatch and grid curtailment. Compares each MPPT against the fleet median. |
| **Fewer false alarms** | Understands plant ramp-up, forced curtailment, night (sunset to sunrise), passing clouds and disagreeing irradiance sensors, and holds back alerts that those explain. |
| **Tracker monitoring** | Receives tracker angle and mode over MQTT and keeps a history per tracker. |
| **Web dashboard** | FastAPI app with plant overview, plant map, PR, temperature, DC current, AC power, sensors, analysis, tracker field and data-quality views, pushed live over WebSockets. |
| **Telegram bots** | Status, PR, inverter, alert, energy and weather commands, plus throttled alert messages. |
| **Android app** | Native Kotlin and Jetpack Compose app: plant summary, power and irradiance graph, heatmap, trackers, strings, sensors, push notifications, in-app update. |
| **Remote commands** | The app and dashboard can ask the plant PC for a fresh tracker, logger or VCOM reading over a signed two-way channel. |
| **Ticketing** | Turns confirmed faults into Odoo tickets, with de-duplication per fault type. |
| **Local AI assistant** | Optional Ollama model that answers questions about the plant from a pre-computed snapshot. |

## Architecture

```mermaid
flowchart LR
    subgraph Sources
        VCOM[VCOM portal]
        LOG[On-site data logger]
        TRK[Tracker controllers]
    end

    subgraph Server["Monitoring server"]
        EXT[Extraction<br/>Playwright]
        RCV[MQTT receiver]
        DB[(SQLite, WAL)]
        WD[Analysis watchdog]
        API[FastAPI dashboard<br/>and mobile API]
        TG[Telegram bots]
        PUSH[Push sender]
        TIX[Ticket engine]
    end

    subgraph Users
        WEB[Web dashboard]
        APP[Android app]
        CHAT[Telegram]
        ODOO[Odoo]
    end

    VCOM --> EXT --> DB
    LOG --> DB
    TRK --> RCV --> DB
    DB --> WD --> DB
    DB --> API
    WD --> TG --> CHAT
    WD --> PUSH --> APP
    WD --> TIX --> ODOO
    API --> WEB
    API --> APP
```

One orchestrator process (`run_monitor.py`) starts and supervises every service. The server is reached
through a Cloudflare Tunnel, so no inbound port is opened on the plant network.

## Tech stack

| Layer | Technology |
|---|---|
| Extraction | Python, Playwright (headless Chromium) |
| Storage | SQLite in WAL mode, pandas |
| Backend | FastAPI, uvicorn, WebSockets |
| Messaging | MQTT (amqtt broker, paho client), Telegram Bot API, Firebase Cloud Messaging |
| Web front end | Plain HTML, CSS and JavaScript, ApexCharts, Lucide icons |
| Android | Kotlin, Jetpack Compose, Material 3, OkHttp, kotlinx.serialization |
| Remote access | Cloudflare Tunnel |

## Repository layout

```text
.
├── run_monitor.py               # orchestrator: starts and supervises all services
├── vcom_monitor.py              # VCOM extraction loop
├── extraction_code/             # one extractor per metric
├── processor_watchdog_final.py  # fault analysis and alert rules
├── mppt_dc_analyzer.py          # MPPT current comparison
├── db/                          # database access, logger fill, remote commands
├── dashboard/                   # FastAPI app, mobile API, static pages
├── plants/                      # plant names from .env; plant2: extractor, analyzer, bot
├── tracker_testing/             # MQTT broker and tracker receiver
├── telegram_bot.py              # Telegram commands and alerts
├── push.py                      # phone notifications
├── odoo_ticket_engine.py        # fault-to-ticket bridge
├── llm_agent.py                 # optional local AI assistant
├── android-app/                 # native Android app
├── tests/                       # checks for the mobile API, push and alert logic
└── docs/                        # design and analysis notes
```

## Android app

The app lives in [`android-app/`](android-app/) and talks to the server's `/api/mobile/*` routes.

- One shared login, usable on several phones.
- Auto-refresh, with buttons to request a fresh reading from the plant.
- Push notifications for critical alerts, sent once per alert and not repeated for hours.
- Values substituted from the data logger are marked as such.
- Updates itself from the server with one tap.

Build instructions are in [`android-app/README.md`](android-app/README.md).

## Running it

You need your own VCOM account, your own plant description files and Python 3.10 or newer.

```bash
git clone https://github.com/MuhammadAbbasi/PV-Plant-Monitor.git
cd PV-Plant-Monitor
pip install -r requirements.txt
playwright install chromium
cp .env.example .env        # then fill it in
python run_monitor.py
```

Credentials are read from files that are never committed: `.env`, `config.json` and `user_settings.json`.
The dashboard login, Telegram tokens, Odoo account and Firebase key are all supplied that way.
[`.env.example`](.env.example) lists every variable the code reads.

## Plants

Each plant has an **id** (`plant1`, `plant2`, ...) and a **name**. The id is what the code, the routes and the
database use and it never changes. The name is free text from `.env` and is what the app, push notifications
and Telegram show:

```ini
PLANT1_NAME=North field
PLANT2_NAME=Hill site
```

`plant1` is the original pipeline (tracker plant, portal plus on-site logger). `plant2` is a self-contained
module in [`plants/plant2/`](plants/plant2/) with its own extractor, analyzer, database and Telegram bot,
described by one `config.json`.

### Adding a plant

A new plant follows the `plant2` pattern:

1. Copy `plants/plant2/` to `plants/plant3/` and describe the plant in its `config.json`
   (capacity, transformers, inverters, strings).
2. Add `PLANT3_NAME` and the plant's portal and Telegram variables to `.env`.
3. Register its extractor and bot in the `SERVICES` list of `run_monitor.py`.
4. Add it to `PLANTS` in `push.py` and `dashboard/mobile_api.py`, and give it its routes
   (copy `dashboard/plant2_routes.py`).

Steps 3 and 4 are still done by hand: the mobile API and the app's summary screen are written for two plants.

## Security

- Every dashboard route, the WebSocket and the static files require a login.
- Secrets stay in git-ignored files; the settings routes never return tokens to the browser.
- Remote commands to the plant PC are signed with a key that exists only on the two machines.
- Security headers (`Content-Security-Policy`, `X-Frame-Options`, `X-Content-Type-Options`) are set on every response.
- The app only accepts updates signed with the release key.

## What is not in this repository

| Left out | Why |
|---|---|
| Plant names, layouts, drawings and coordinates | They describe a real energy installation. |
| Company name and logos | Replaced with this project's own name and logo. |
| Device serial numbers and string mappings | Plant-specific. |
| Runtime state and databases | Operational data. |
| Credentials, signing keys, Firebase config | Secrets. |
| Live addresses and portal system IDs | Replaced with `example.com` and placeholders. |

## License

[PolyForm Noncommercial License 1.0.0](LICENSE.md). You may use, study, change and share this code for any
**noncommercial** purpose. Commercial use is not allowed without written permission from the author.

> Required Notice: Copyright (c) 2026 Muhammad Abbasi (https://github.com/MuhammadAbbasi/PV-Plant-Monitor)

Bundled third-party libraries keep their own licenses. If you adapt the code, make sure you comply with your
monitoring portal's terms of service and with local regulations.
