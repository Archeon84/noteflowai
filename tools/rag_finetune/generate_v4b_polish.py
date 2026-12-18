"""Generate targeted v4b polish dataset (160 SFT + 120 DPO) to fix 6 base-v4 regressions.

Targets (on top of outputs_v4/noteflow-qwen35-08b-merged):
  1. 40 SFT + 30 DPO: SLIDE_OUTLINE strict SLIDE 1:/SLIDE 2: headers (zero ##/preamble)
  2. 40 SFT + 30 DPO: GENERAL_ASSISTANT multi-bullet warm replies (zero [1]/[2] leaks)
  3. 30 SFT + 25 DPO: Full & partial refusals ("Based on your notes, I don't have information about ...", zero [N] on refusal)
  4. 20 SFT + 15 DPO: Multi-note citations preserving Arabic digits (e.g. "3", "4", never "Three")
  5. 30 SFT + 20 DPO: Replay anchors from data_v4 (selective_filtering, detailed_summary, verbatim_numeric, temporal_conflict, bilingual EN/BM)

Strictly disjoint synthetic names/entities from tools/rag_eval/cases.jsonl.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import random
import re
import sys
from pathlib import Path
from typing import Any

FINETUNE_DIR = Path(__file__).resolve().parent
EVAL_DIR = FINETUNE_DIR.parent / "rag_eval"
sys.path.insert(0, str(FINETUNE_DIR))
sys.path.insert(0, str(EVAL_DIR))

from generate_dataset import (  # noqa: E402
    NOTE_RULE_VARIANTS,
    fmt_iso,
    make_temporal_header,
    validate_sft_example,
    wrap_dpo,
    wrap_sft,
)
from grader import is_refusal, load_jsonl, parse_slide_outline  # noqa: E402

FORBIDDEN_EVAL_ENTITIES = [
    "Pomodoro",
    "10:30 PM",
    "nightly backup",
    "onboarding guide",
    "Kamarul Zaman",
    "Nadia Farhana",
    "Maisarah Liyana",
    "Divya Menon",
    "INV-9012",
    "SQLCipher",
    "LiteRT",
    "TCP vs UDP",
    "ThinkPad X1 Carbon",
    "Low Yat Plaza",
    "7,899",
    "NoteFlow v2.4",
    "Android engineers",
]

WORDS_MAP = {
    2: "Two",
    3: "Three",
    4: "Four",
    5: "Five",
    6: "Six",
    7: "Seven",
    8: "Eight",
    9: "Nine",
}


def build_slide_examples(rng: random.Random) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """40 SFT + 30 DPO strict SLIDE 1:/SLIDE 2: outline examples."""
    topics = [
        ("Aurora Sync Engine", "Background Sync", "Encrypts local sqlite logs", "Batches compact delta frames over Wi-Fi", "Conflict Handling", "Resolves edits with last-modified timestamps", "Queues offline mutations until signal returns"),
        ("VeloPay Checkout", "Fast Checkout Flow", "Supports biometric tap-to-pay approvals", "Validates offline merchant tokens in milliseconds", "Fraud Controls", "Flags anomalous velocity spikes before settlement", "Enforces per-device daily spending caps"),
        ("Kestrel Cloud Mesh", "Edge Routing", "Routes API traffic to the nearest regional pop", "Caches immutable static assets in memory", "Observability", "Streams structured request traces every 15 seconds", "Alerts on-call engineers when p99 latency spikes"),
        ("BreezeHealth Portal", "Patient Intake", "Captures medication allergies during check-in", "Verifies clinic insurance eligibility automatically", "Follow-Up Care", "Schedules lab reminders 48 hours in advance", "Shares encrypted discharge summaries with specialists"),
        ("HarborGrid Telemetry", "Sensor Ingestion", "Collects tide and wind readings from 12 buoys", "Compresses time-series packets before satellite uplink", "Fleet Alerts", "Triggers harbor safety warnings during squalls", "Tracks battery voltage across offshore stations"),
        ("Pinecone Ledger", "Expense Capture", "Extracts merchant totals from paper receipts locally", "Tags recurring vendor invoices by cost center", "Month-End Close", "Reconciles multi-currency bank statements automatically", "Exports audit-ready CSV ledgers for finance"),
        ("Monsoon Weather Kit", "Radar Forecasting", "Blends regional radar sweeps every 10 minutes", "Models flash-flood risk along river basins", "Public Warnings", "Dispatches multilingual SMS alerts to districts", "Logs historical rainfall totals for urban planners"),
        ("Solaris Home Hub", "Solar Scheduling", "Shifts EV charging to peak midday rooftop generation", "Monitors home battery state of charge continuously", "Grid Savings", "Exports surplus kilowatt hours during peak tariffs", "Provides weekly kilowatt cost breakdowns"),
        ("Nutmeg POS Terminal", "Counter Operations", "Processes split-bill payments without cloud round-trips", "Prints kitchen order tickets over local Wi-Fi", "Inventory Sync", "Deducts ingredient counts on every completed order", "Alerts managers when cold-storage items run low"),
        ("Coral Reef Tracker", "Dive Survey Capture", "Logs transect GPS coordinates underwater via acoustic tags", "Stores macro coral bleaching photos locally on tablets", "Conservation Reporting", "Aggregates reef health scores across 8 atolls", "Shares standardized CSV surveys with marine biologists"),
        ("Looma Reader", "Focused Reading", "Strips web clutter into distraction-free EPUB chapters", "Saves highlighted margin notes in plain Markdown", "Offline Sync", "Carries full reading lists onto flights without Wi-Fi", "Estimates remaining chapter time from reading pace"),
        ("CivicTransit Planner", "Commuter Routing", "Combines light rail and feeder bus arrival feeds", "Recalculates transfers dynamically when trains delay", "Accessibility", "Highlights step-free station elevators along every route", "Supports high-contrast audio stop announcements"),
        ("TimberWork Planner", "Workshop Layout", "Optimizes plywood sheet cuts to reduce offcut waste", "Tracks blade wear across miter and table saws", "Client Estimates", "Calculates board-foot lumber quotes automatically", "Bundles hardware fasteners into printable pick lists"),
        ("AmberVault Backup", "Snapshot Protection", "Encrypts workstation snapshots with hardware keys", "Deduplicates unchanged code blocks across versions", "Disaster Recovery", "Tests archive integrity automatically every Sunday", "Restores single folders in seconds without full unpack"),
        ("ZenGarden Companion", "Planting Calendar", "Recommends frost-safe sowing windows by postcode", "Tracks compost moisture and turning intervals", "Harvest Logs", "Records seasonal crop yields across raised beds", "Suggests companion herbs to deter aphids naturally"),
        ("Quarry Fleet Dispatch", "Haulage Routing", "Assigns dump trucks to active quarry benches in real time", "Monitors axle load limits at weighbridge checkpoints", "Maintenance", "Schedules hydraulic fluid checks every 250 engine hours", "Flags tire pressure drops before blowout risk"),
        ("Meridian Audio Studio", "Multitrack Editing", "Processes vocal noise reduction directly on laptop CPU", "Aligns podcast stems automatically using waveform peaks", "Mastering Export", "Normalizes LUFS loudness targets for streaming feeds", "Embeds chapter artwork inside MP3 and AAC files"),
        ("Beacon Campus Map", "Indoor Wayfinding", "Guides visitors across multi-floor science buildings", "Locates accessible ramps and quiet study pods", "Event Schedules", "Displays live lecture room occupancy on kiosks", "Sends gate-change updates to registered attendees"),
        ("Folio Art Archive", "Cataloging", "Records canvas dimensions, provenance, and restoration notes", "Stores high-resolution lighting photos for condition checks", "Exhibition Loans", "Tracks crate transit temperatures across museums", "Generates insurance valuation certificates automatically"),
        ("cobalt CI Runner", "Build Pipelines", "Spins up ephemeral Linux sandboxes in under 3 seconds", "Caches dependency layers across feature branches", "Release Gates", "Blocks merges when flaky integration suites regress", "Posts compact benchmark diffs directly on pull requests"),
        ("Delta Cargo Customs", "Manifest Filing", "Validates HS tariff codes before container loading", "Cross-checks packing weights against bill-of-lading totals", "Port Clearance", "Monitors customs inspection holds across 6 terminals", "Archives signed inspection releases for 7 years"),
        ("Prism Color Lab", "Palette QA", "Audits foreground-to-background contrast ratios against WCAG AA", "Simulates color blindness across mobile UI screens", "Design Tokens", "Exports synchronized CSS and Kotlin theme constants", "Flags unmapped hex literals during pull-request checks"),
        ("Horizon Flight Log", "Preflight Checks", "Guides pilots through weather briefing and weight balance", "Logs fuel burn rates against reserve minimums", "Airframe Hours", "Tracks propeller and avionics inspection intervals", "Generates signed digital logbooks for aviation audits"),
        ("Kite Classroom Kit", "Offline Lessons", "Delivers interactive physics simulations without school Wi-Fi", "Collects student quiz answers over local peer mesh", "Teacher Review", "Highlights tricky quiz concepts for morning recap", "Exports weekly attendance rosters to spreadsheets"),
        ("Ripple Water Utility", "Leak Detection", "Analyzes overnight meter flows for hidden pipe bursts", "Maps pressure zones across aging municipal mains", "Field Crews", "Routes repair vans with valve shutoff schematics", "Notifies affected blocks before scheduled pressure tests"),
        ("Saffron Kitchen App", "Menu Engineering", "Calculates per-plate food cost from supplier invoices", "Adjusts prep quantities based on weekend reservations", "Food Safety", "Logs walk-in chiller temperatures every 4 hours", "Alerts chefs when allergen labels need review"),
        ("Glacier Cold Chain", "Vaccine Transport", "Records insulated box probe readings every 5 minutes", "Flags lid-open excursions via Bluetooth logger", "Compliance", "Attaches tamper-evident PDF temperature logs to shipments", "Verifies courier handoff signatures at rural clinics"),
        ("Summit Trail Watch", "Trail Safety", "Logs hiker check-ins at backcountry trailhead beacons", "Broadcasts avalanche bulletins over low-power VHF", "Search Support", "Shares last known GPS waypoints with ranger teams", "Maps emergency shelter cabins and water springs"),
        ("Verge Fleet EV", "Depot Charging", "Balances charger kW limits across 24 delivery vans", "Prioritizes early-morning routes for 100% battery target", "Cost Control", "Avoids utility demand surcharges during evening peaks", "Reports regenerative braking efficiency per driver"),
        ("Craftsman Print Ops", "Press Calibration", "Checks CMYK ink density strips every 500 sheets", "Schedules automatic blanket wash cycles between jobs", "Fulfillment", "Groups regional parcels onto consolidated courier pallets", "Tracks paper roll stock down to the meter"),
        ("Atlas Legal Vault", "Clause Search", "Indexes signed vendor MSAs locally without cloud upload", "Highlights non-standard indemnity clauses during review", "Renewal Radar", "Alerts counsel 60 days before auto-renewal deadlines", "Exports redlined comparison tables for partners"),
        ("Orchid Lab LIMS", "Sample Tracking", "Barcodes blood vials from collection to centrifuge", "Enforces dual-technician sign-off on critical assays", "Quality Audits", "Calibrates pipette accuracy logs every Monday morning", "Redacts patient identifiers in external research exports"),
        ("banyan Microcredit", "Field Collections", "Records group loan repayments securely while offline", "Prints instant thermal receipts for rural borrowers", "Portfolio Health", "Spots regional repayment delays early each month", "Supports Bahasa Melayu and English receipts"),
        ("Dynamo Grid Micro", "Microgrid Control", "Island-switches clinic power during utility blackouts", "Balances diesel backup runtime with solar banks", "Diagnostics", "Monitors inverter harmonics across critical wards", "Logs outage durations for resilience reporting"),
        ("Pebble Habit Journal", "Daily Check-Ins", "Prompts gentle two-minute morning intention notes", "Visualizes weekly streak consistency without guilt badges", "Privacy Design", "Keeps personal reflections strictly on user hardware", "Exports clean monthly summaries in Markdown"),
        ("Cortex Speech Notes", "Voice Capture", "Transcribes meeting memos locally with punctuation", "Separates speaker turns cleanly in quiet conference rooms", "Action Tracking", "Groups follow-up tasks by owner after meetings", "Keeps sensitive client discussions off third-party clouds"),
        ("Drift Marine Charts", "Depth Sounding", "Overlays updated harbor shoaling surveys offline", "Tracks anchor drag radius overnight on anchored boats", "Passage Planning", "Computes tidal gate windows along coastal channels", "Saves waypoint routes in standard GPX bundles"),
        ("Anchor Payroll", "Run Automation", "Calculates statutory EPF and SOCSO deductions automatically", "Validates bank IBAN details before batch payout", "Employee Access", "Delivers password-protected monthly payslips on time", "Generates annual tax summary forms in one click"),
        ("Forge Hardware QA", "Bench Testing", "Runs automated UART and GPIO self-tests on PCBs", "Logs thermal camera hotspots during 4-hour burn-in", "Yield Analytics", "Traces component failures back to solder reel batches", "Halts assembly line when defect rates exceed thresholds"),
        ("Canopy Forest Audit", "Drone Mapping", "Stitches multispectral canopy flights for tree counts", "Detects early bark-beetle stress from leaf reflectance", "Carbon Reporting", "Calculates plot biomass estimates for verification audits", "Archives geo-referenced orthomosaics by compartment"),
    ]

    sys_variants = [
        "You are a presentation assistant. Convert the provided text into a structured slide outline using exact headers:\nSLIDE 1: <Title>\n- <bullet>\nSLIDE 2: <Title>\n- <bullet>",
        "[MODE: SLIDE_OUTLINE]\nConvert the following content into clear presentation slides using exact headers:\nSLIDE 1: <Title>\n- <bullet>\nSLIDE 2: <Title>\n- <bullet>",
    ]
    user_prefixes = [
        "",
        "Convert this into a clean presentation slide outline:\n\n",
        "Organize these details into slides:\n\n",
        "Create a slide deck outline from this summary:\n\n",
    ]

    sft_rows: list[dict[str, Any]] = []
    dpo_rows: list[dict[str, Any]] = []

    for idx, (name, s1_title, b1, b2, s2_title, b3, b4) in enumerate(topics):
        sys_prompt = sys_variants[idx % len(sys_variants)]
        raw_text = (
            f"{name} focuses on {s1_title.lower()}: it {b1[0].lower() + b1[1:]} "
            f"and {b2[0].lower() + b2[1:]}. For {s2_title.lower()}, the platform "
            f"{b3[0].lower() + b3[1:]} and {b4[0].lower() + b4[1:]}."
        )
        prefix = user_prefixes[idx % len(user_prefixes)]
        user_msg = f"{prefix}{raw_text}" if prefix else raw_text

        chosen = (
            f"SLIDE 1: {name} - {s1_title}\n"
            f"- {b1}.\n"
            f"- {b2}.\n\n"
            f"SLIDE 2: {s2_title}\n"
            f"- {b3}.\n"
            f"- {b4}."
        )
        rejected = (
            f"## {name} Overview\n\n"
            f"Here is a structured summary of the key features covered in {name}:\n\n"
            f"- **{s1_title}**: {b1} and {b2}.\n"
            f"- **{s2_title}**: {b3} and {b4}."
        )

        sft_ex = wrap_sft(sys_prompt, user_msg, chosen, "action_and_protocols")
        validate_sft_example(sft_ex)
        ok, err = parse_slide_outline(chosen, min_slides=2)
        if not ok:
            raise AssertionError(f"Invalid slide chosen: {err}")
        sft_rows.append(sft_ex)

        if idx < 30:
            dpo_rows.append(wrap_dpo(sys_prompt, user_msg, chosen, rejected, "action_and_protocols"))

    rng.shuffle(sft_rows)
    rng.shuffle(dpo_rows)
    return sft_rows, dpo_rows


def build_general_assistant_examples(rng: random.Random) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """40 SFT + 30 DPO multi-bullet GENERAL_ASSISTANT examples with zero [1]/[2] leaks."""
    sys_variants = [
        (
            "[MODE: GENERAL_ASSISTANT]\n"
            "You are NoteFlow AI in General Knowledge Assistant mode. Answer the user's question accurately, "
            "warmly, and thoroughly in clear, friendly natural English using your general knowledge. "
            "Do NOT include [1]/[2] citation tags. Do NOT say information is missing from notes."
        ),
        (
            "[MODE: GENERAL_ASSISTANT]\n"
            "=== OFFLINE GENERAL ASSISTANT RULES ===\n"
            "- Answer helpfully using general knowledge in friendly, clear natural English.\n"
            "- Use ## headings and complete-sentence bullets when helpful.\n"
            "- Never add [1], [2], or note citation brackets, and never mention missing notes."
        ),
    ]

    qa_pairs = [
        ("What is the difference between REST and GraphQL APIs?", "## REST vs GraphQL",
         "Both REST and GraphQL let client apps fetch and update data over HTTP, though they structure requests quite differently:",
         [("Endpoint Structure", "REST exposes separate URL endpoints per resource such as `/users` or `/orders`, while GraphQL typically serves all queries through a single `/graphql` endpoint."),
          ("Data Fetching", "REST responses return fixed server-defined payloads, whereas GraphQL lets the client specify exact fields to avoid over-fetching or under-fetching."),
          ("Caching & Simplicity", "REST integrates naturally with standard HTTP caching, while GraphQL shines when complex frontends need nested data in one round-trip.")]),
        ("How do SQL and NoSQL databases compare?", "## SQL vs NoSQL Databases",
         "SQL and NoSQL databases optimize for different data shapes and scaling trade-offs:",
         [("Schema & Structure", "SQL databases store structured rows in rigid tables with predefined columns, while NoSQL stores flexible documents, key-value pairs, or graphs."),
          ("Consistency & Joins", "Relational SQL engines excel at multi-table joins and strict ACID transactions, making them ideal for financial ledgers."),
          ("Horizontal Scaling", "Document and key-value NoSQL stores often partition cleanly across many distributed nodes for high-throughput workloads.")]),
        ("What separates HTTP from HTTPS?", "## HTTP vs HTTPS",
         "HTTP and HTTPS speak the same web protocol, with HTTPS adding cryptographic protection in transit:",
         [("Encryption", "HTTP sends requests and responses in plain text, whereas HTTPS wraps traffic inside TLS encryption so eavesdroppers cannot read payloads."),
          ("Server Identity", "HTTPS uses digital certificates signed by trusted authorities so browsers can verify they are talking to the genuine domain."),
          ("Data Integrity", "TLS prevents intermediaries from silently tampering with headers, scripts, or page content on public Wi-Fi networks.")]),
        ("Explain the difference between a stack and a queue.", "## Stack vs Queue",
         "Stacks and queues are fundamental linear data structures distinguished by which element leaves first:",
         [("Ordering Rule", "A stack follows Last-In, First-Out (LIFO) ordering like a pile of plates, while a queue follows First-In, First-Out (FIFO) like a ticket line."),
          ("Core Operations", "Stacks push and pop from the same top end, whereas queues enqueue at the back and dequeue from the front."),
          ("Everyday Uses", "Programs rely on stacks for function call frames and undo history, while queues coordinate print jobs, task workers, and network buffers.")]),
        ("What is the difference between a process and a thread?", "## Process vs Thread",
         "Processes and threads are both units of execution managed by an operating system, but they isolate memory differently:",
         [("Memory Space", "Each process runs in its own isolated virtual address space, whereas threads inside the same process share heap memory and open file handles."),
          ("Fault Isolation", "If one process crashes, the OS prevents it from corrupting neighboring processes, while an unhandled crash in one thread can bring down its entire process."),
          ("Creation Overhead", "Spawning a thread is much lighter and faster than launching a full process, though shared memory requires careful synchronization.")]),
        ("When should I choose synchronous vs asynchronous programming?", "## Synchronous vs Asynchronous Code",
         "Synchronous and asynchronous execution differ in whether a caller waits before moving on:",
         [("Blocking Behavior", "Synchronous calls pause the current thread until I/O finishes, whereas asynchronous calls yield control so other work runs while waiting."),
          ("Throughput Under I/O", "Network servers and mobile UIs use async I/O so disk reads or slow API calls never freeze frames or tie up worker threads."),
          ("Code Readability", "Straightforward CPU scripts are often cleaner synchronously, while concurrent network pipelines benefit greatly from async/await.")]),
        ("How is caching different from a primary database?", "## Cache vs Primary Database",
         "A cache and a database work together to balance speed with durable storage:",
         [("Speed vs Durability", "Caches like Redis keep hot items in RAM for sub-millisecond reads, while databases persist records reliably on disk."),
          ("Source of Truth", "Databases hold the authoritative long-term state, whereas cached entries are disposable copies that can expire via TTL eviction."),
          ("Workload Relief", "Placing a cache in front of frequent read queries absorbs traffic spikes and keeps database CPU usage predictable.")]),
        ("What is the difference between encryption and hashing?", "## Encryption vs Hashing",
         "Encryption and hashing both transform readable data, yet only one is designed to be reversed:",
         [("Reversibility", "Encryption is two-way using a secret key so authorized parties can decrypt ciphertext, whereas cryptographic hashing is one-way."),
          ("Primary Goal", "Encryption protects confidentiality when messages are sent or stored, while hashing verifies integrity and safely stores password digests."),
          ("Output Behavior", "Even a single-character change completely scrambles a fixed-length SHA-256 hash, making tampering immediately obvious.")]),
        ("Compare compilers and interpreters.", "## Compiler vs Interpreter",
         "Compilers and interpreters turn human-readable source code into machine actions using different timing:",
         [("Translation Timing", "A compiler translates the whole program into native machine binaries ahead of time, while an interpreter reads and executes code statement by statement."),
          ("Runtime Performance", "Compiled binaries typically run faster at launch with lower CPU overhead because optimization happens before execution."),
          ("Developer Iteration", "Interpreted languages like Python simplify rapid prototyping and cross-platform scripting without a separate build step.")]),
        ("What distinguishes monolithic architecture from microservices?", "## Monolith vs Microservices",
         "Monoliths and microservices differ in how software components are packaged and deployed:",
         [("Deployment Unit", "A monolith ships as one cohesive codebase and binary, whereas microservices split capabilities into independently deployable services."),
          ("Operational Complexity", "Monoliths are far simpler to test, trace, and refactor early on because function calls stay in memory instead of crossing a network."),
          ("Team Scaling", "Large organizations adopt microservices when separate product teams need independent release cadences and isolated scaling.")]),
        ("How does Git merge differ from Git rebase?", "## Git Merge vs Git Rebase",
         "Both Git merge and Git rebase integrate work from one branch into another, leaving different commit histories:",
         [("History Shape", "Merging preserves full branching context by creating a new merge commit, while rebasing replays your commits sequentially atop the target branch."),
          ("Safety on Shared Branches", "Rebasing rewrites commit hashes, so teams stick to merging on public branches that collaborators already pulled."),
          ("Log Cleanliness", "Interactive rebase helps tidy local work-in-progress commits into a linear timeline before opening a pull request.")]),
        ("What is the difference between OAuth 2.0 and JWT?", "## OAuth 2.0 vs JWT",
         "OAuth 2.0 and JSON Web Tokens solve adjacent security problems and are frequently paired together:",
         [("Framework vs Format", "OAuth 2.0 is an authorization protocol defining consent flows and scopes, whereas a JWT is a compact signed token format."),
          ("Stateless Verification", "When an OAuth server issues an access token formatted as a JWT, resource APIs can check its cryptographic signature locally."),
          ("Separation of Roles", "You can use OAuth with opaque random strings instead of JWTs, or use JWTs in custom session flows outside OAuth.")]),
        ("Compare IPv4 and IPv6 addressing.", "## IPv4 vs IPv6",
         "IPv6 was designed to succeed IPv4 after global internet growth exhausted traditional address space:",
         [("Address Length", "IPv4 relies on 32-bit addresses written as four decimal octets, offering roughly 4.3 billion combinations, while IPv6 uses 128-bit hexadecimal addresses."),
          ("Address Availability", "Because IPv4 addresses ran scarce, networks needed NAT translation, whereas IPv6 gives devices direct globally unique addresses."),
          ("Header Design", "IPv6 simplifies packet headers and removes broadcast storms in favor of targeted multicast discovery.")]),
        ("When should an app use WebSockets instead of HTTP polling?", "## Polling vs WebSockets",
         "Polling and WebSockets both bring fresh updates to a client, but their network patterns differ markedly:",
         [("Connection Lifecycle", "HTTP polling opens repeated timed requests asking if anything changed, whereas a WebSocket upgrades once into a persistent full-duplex channel."),
          ("Latency & Bandwidth", "WebSockets push chat messages or live price ticks immediately without sending redundant HTTP headers every few seconds."),
          ("Server Simplicity", "Occasional polling works well over standard stateless servers for slow updates, while WebSockets excel at real-time collaboration.")]),
        ("How do SSDs differ from traditional HDDs?", "## SSD vs HDD Storage",
         "Solid-state drives and hard disk drives store persistent data using very different physical mechanisms:",
         [("Hardware Mechanism", "HDDs read magnetic platters via a moving mechanical actuator arm, while SSDs store bits silently in solid NAND flash chips."),
          ("Random Access Speed", "Because SSDs have zero seek delay, operating system boot times and random database lookups run orders of magnitude faster."),
          ("Durability & Cost", "SSDs shrug off everyday laptop vibration, whereas high-capacity HDDs remain much cheaper per terabyte for archival backups.")]),
        ("Explain unit tests vs integration tests.", "## Unit Tests vs Integration Tests",
         "Healthy test suites blend fast unit checks with realistic integration coverage:",
         [("Scope of Testing", "Unit tests isolate one function or class with fake dependencies, while integration tests verify how real modules, databases, or APIs work together."),
          ("Execution Speed", "Hundreds of unit tests finish in milliseconds during editing, giving instant feedback on edge-case logic."),
          ("Bug Discovery", "Integration tests catch schema mismatches, SQL syntax errors, and serialization bugs that mocks alone might hide.")]),
        ("What do DNS and DHCP do on a network?", "## DNS vs DHCP",
         "DNS and DHCP automate essential addressing tasks whenever a device joins a network:",
         [("Device Configuration", "DHCP automatically leases a local IP address, subnet mask, and default gateway when your phone connects to Wi-Fi."),
          ("Name Resolution", "DNS acts like the internet's directory by translating human-friendly domain names into numerical IP addresses."),
          ("Working Together", "DHCP usually tells your device which DNS server IP to ask before any webpage loads.")]),
        ("How does BFS differ from DFS in graph traversal?", "## Breadth-First vs Depth-First Search",
         "Breadth-first search (BFS) and depth-first search (DFS) explore graph nodes in opposite directions:",
         [("Traversal Order", "BFS explores every neighbor one hop away before moving deeper using a queue, whereas DFS follows one path to its end using a stack or recursion."),
          ("Shortest Paths", "On unweighted graphs, BFS guarantees finding the shortest-hop path from the start node to any target."),
          ("Use Cases", "DFS fits topological sorting, cycle detection, and maze backtracking with lower memory on deep trees.")]),
        ("Compare RAM and ROM in a computer system.", "## RAM vs ROM",
         "RAM and ROM serve distinct roles in holding active data versus permanent startup instructions:",
         [("Volatility", "RAM (Random Access Memory) clears completely when power turns off, whereas ROM (Read-Only Memory) retains data permanently."),
          ("Read & Write Behavior", "Programs read and rewrite RAM constantly for running apps and caches, while ROM primarily stores immutable firmware or bootloaders."),
          ("Speed & Capacity", "Modern devices carry gigabytes of fast DRAM for multitasking alongside tiny flash/ROM chips for initial boot code.")]),
        ("What is the difference between a virtual machine and a container?", "## Virtual Machine vs Container",
         "Virtual machines and containers both package isolated software environments at different abstraction layers:",
         [("OS Overhead", "Each virtual machine boots a complete guest operating system and kernel over a hypervisor, while containers share the host OS kernel."),
          ("Startup Time", "Containers launch in fractions of a second using lightweight namespaces and cgroups, whereas VMs often take tens of seconds to boot."),
          ("Isolation Boundary", "VMs give strong hardware-level kernel separation for multi-tenant clouds, while containers maximize density and portable builds.")]),
        ("How does TCP congestion control avoid network collapse?", "## How TCP Congestion Control Works",
         "TCP dynamically adjusts sending rates so shared internet links stay stable without overwhelming routers:",
         [("Slow Start Ramp", "A new TCP connection starts with a conservative congestion window and doubles it rapidly until detecting packet loss or delay."),
          ("Loss Reaction", "When duplicate acknowledgments or timeouts signal dropped packets, TCP cuts its window smoothly to ease router queues."),
          ("Fairness", "Gradual additive probing lets competing flows share bottleneck bandwidth fairly over time.")]),
        ("What makes public-key cryptography work?", "## Understanding Public-Key Cryptography",
         "Public-key (asymmetric) cryptography replaces shared pre-arranged secrets with mathematically linked key pairs:",
         [("Key Pair Roles", "Anything encrypted with a recipient's freely shared public key can only be unlocked by their secret private key."),
          ("Digital Signatures", "Signing a digest with a private key lets anyone verify authenticity using the signer's public key."),
          ("Hybrid Efficiency", "Because asymmetric math is CPU-heavy, TLS uses it briefly during handshake setup to exchange fast symmetric AES session keys.")]),
        ("Why do mobile apps use SQLite WAL mode?", "## Why Use SQLite WAL Mode",
         "Write-Ahead Logging (WAL) improves SQLite concurrency compared with traditional rollback journals:",
         [("Concurrent Reads", "In WAL mode, readers continue querying consistent database snapshots cleanly even while a background writer commits changes."),
          ("Sequential Writes", "Appending pages sequentially to the `-wal` file reduces random disk seeks on mobile flash storage."),
          ("Clean Checkpointing", "SQLite folds completed WAL frames back into the main database file automatically during checkpoints.")]),
        ("What causes floating-point rounding quirks like 0.1 + 0.2?", "## Floating-Point Precision Explained",
         "Binary floating-point numbers occasionally show tiny decimal offsets because of base-2 representation:",
         [("Binary Fractions", "Just as 1/3 repeats endlessly in base-10 decimals, simple fractions like 0.1 repeat endlessly in IEEE 754 binary."),
          ("Rounding at Storage", "Because hardware stores finite mantissa bits, tiny rounding discrepancies accumulate across arithmetic steps."),
          ("Currency Workaround", "Financial apps avoid binary float drift by storing amounts as integer minor units like cents or using decimal types.")]),
        ("How does garbage collection free unused memory?", "## How Garbage Collection Works",
         "Garbage collectors automate heap cleanup so developers avoid manual free bugs:",
         [("Reachability Tracing", "Collectors start from active stack roots and globals, marking every live object reachable through references."),
          ("Reclaiming Unreachable Objects", "Any heap allocations no longer reachable by running code are swept or compacted to reclaim free space."),
          ("Generational Tuning", "Most short-lived temporary objects die young, so modern runtimes scan young nursery heaps far more frequently.")]),
        ("What is the role of an HTTP reverse proxy?", "## Role of a Reverse Proxy",
         "A reverse proxy sits in front of backend servers, acting as a single front door for incoming clients:",
         [("TLS & Load Balancing", "It terminates HTTPS certificates centrally and distributes incoming traffic evenly across healthy application instances."),
          ("Caching & Compression", "Reverse proxies serve compressed static assets quickly and shield origin backends from repetitive requests."),
          ("Security Hiding", "Clients only see the proxy's public address, keeping internal service ports and topologies private.")]),
        ("Explain the CAP theorem in simple terms.", "## Understanding the CAP Theorem",
         "The CAP theorem describes a fundamental guarantee limit during network failures in distributed stores:",
         [("Three Properties", "A distributed data store tracks Consistency (every node sees the latest write), Availability (non-failing nodes answer), and Partition tolerance."),
          ("During Network Splits", "Because network cables or links can always drop packets, a partitioned cluster must pick either strict consistency or high availability."),
          ("Normal Operation", "When the network is healthy without partitions, modern databases can deliver both low latency and strong consistency.")]),
        ("Why are B-trees popular for database indexes?", "## Why Databases Use B-Trees",
         "B-trees keep ordered index data shallow and disk-friendly across millions of rows:",
         [("Wide Fan-Out", "Each B-tree node holds dozens or hundreds of sorted keys matching OS page sizes, keeping tree height just 3 or 4 levels deep."),
          ("Fast Range Scans", "Leaf nodes link sequentially in B+ trees, turning sorted `BETWEEN` and prefix queries into smooth linear scans."),
          ("Self-Balancing", "Automatic node splits and merges ensure inserts never degrade the tree into an unbalanced linked list.")]),
        ("How does CORS protect browser users?", "## How CORS Works in Browsers",
         "Cross-Origin Resource Sharing (CORS) governs when a webpage on one domain may read responses from another:",
         [("Same-Origin Default", "By default, browsers block JavaScript on `site-a.com` from reading sensitive API payloads returned by `site-b.com`."),
          ("Explicit Server Opt-In", "Servers grant permission via headers like `Access-Control-Allow-Origin` and handle `OPTIONS` preflight checks for custom requests."),
          ("Browser Enforcement", "CORS protects logged-in browser sessions; direct command-line tools like curl do not enforce browser same-origin rules.")]),
        ("What is idempotency in API design?", "## Idempotent APIs Explained",
         "An operation is idempotent when running the exact same request multiple times produces the same final state:",
         [("Safe Retries", "If a mobile client loses Wi-Fi right after sending a `PUT` update or keyed payment call, retrying does not duplicate the effect."),
          ("HTTP Method Behavior", "`GET`, `PUT`, and `DELETE` are designed to be idempotent, whereas repeated `POST` calls normally create fresh records."),
          ("Idempotency Keys", "Payment gateways ask clients for a unique request UUID so duplicate retries return the original saved receipt.")]),
        ("How does UTF-8 encode global text efficiently?", "## How UTF-8 Works",
         "UTF-8 is a variable-width Unicode encoding widely used across the web and modern operating systems:",
         [("ASCII Compatibility", "Standard English letters and digits take just 1 byte and stay identical to classic ASCII files."),
          ("Multibyte Characters", "Accented letters, Asian scripts, and emojis expand smoothly into 2 to 4 bytes using self-synchronizing bit prefixes."),
          ("No Byte-Order Ambiguity", "Unlike UTF-16, UTF-8 streams byte by byte cleanly without endianness surprises across platforms.")]),
        ("What does an ORM do for backend developers?", "## Benefits and Trade-offs of ORMs",
         "Object-Relational Mapping (ORM) libraries bridge application objects and SQL tables:",
         [("Type-Safe Queries", "ORMs let teams query records using native language classes, reducing boilerplate row-mapping code and SQL injection risk."),
          ("Schema Migrations", "Many ORMs track model changes into versioned migration scripts so databases evolve safely alongside code."),
          ("N+1 Watchout", "Lazy-loading nested relations inside loops can emit excessive queries, so engineers still monitor generated SQL.")]),
        ("Explain what a CDN does for website speed.", "## How Content Delivery Networks Work",
         "A Content Delivery Network (CDN) places cached copies of web assets geographically closer to visitors:",
         [("Lower Physical Distance", "Serving images, scripts, and videos from a nearby edge point of presence slashes round-trip travel time."),
          ("Origin Offload", "By absorbing 80% or more of static downloads at the edge, CDNs protect origin servers during viral traffic spikes."),
          ("Edge Resilience", "Anycast routing automatically steers requests around congested links or offline regional data centers.")]),
        ("How do dark mode OLED screens save battery?", "## Why Dark Mode Saves OLED Power",
         "OLED displays conserve energy on dark backgrounds because of how individual pixels emit light:",
         [("Per-Pixel Illumination", "Unlike backlit LCD panels, every OLED organic subpixel generates its own light and shuts completely off for true black."),
          ("Brightness Savings", "Replacing bright white interfaces with dark gray or pure black themes sharply cuts peak current draw."),
          ("Readability Balance", "Slightly softened dark grays often feel gentler on the eyes than stark pure black under harsh contrast.")]),
        ("What is the difference between latency and throughput?", "## Latency vs Throughput",
         "Latency and throughput measure two complementary sides of system performance:",
         [("Latency", "Latency is the time it takes a single request or packet to travel from sender to response, usually measured in milliseconds."),
          ("Throughput", "Throughput tracks how many total requests, rows, or megabytes a system finishes per second under load."),
          ("Tuning Trade-off", "Batching items together boosts overall throughput while occasionally adding small queuing latency to individual items.")]),
        ("How does exponential backoff help retry logic?", "## Exponential Backoff and Jitter",
         "Exponential backoff prevents struggling servers from collapsing under synchronized client retries:",
         [("Growing Wait Gaps", "After each failed call, clients double their pause duration—such as waiting 1s, 2s, 4s, then 8s—before trying again."),
          ("Adding Random Jitter", "Mixing small random delays spreads retry waves out evenly instead of creating thundering herds at exact seconds."),
          ("Recovery Breathing Room", "Transient rate limits or brief restarts resolve smoothly without exhausting connection pools.")]),
        ("What is a dead-letter queue in messaging systems?", "## Purpose of a Dead-Letter Queue",
         "A dead-letter queue (DLQ) acts as a safe holding pen for background messages that repeatedly fail processing:",
         [("Preventing Head-of-Line Blocking", "Moving malformed events to a DLQ keeps healthy messages flowing instead of spinning endlessly on one poison payload."),
          ("Safe Inspection", "Engineers can inspect failed headers, patch parser bugs, and replay fixed messages without losing customer events."),
          ("Alert Thresholds", "Monitoring DLQ depth gives operations teams an immediate signal when downstream dependencies misbehave.")]),
        ("Why do modern apps hash passwords with Argon2 or bcrypt?", "## Why Use Argon2 or bcrypt for Passwords",
         "Fast general hashes like SHA-256 are dangerous for passwords compared with dedicated password KDFs:",
         [("Intentional Slowness", "Argon2 and bcrypt deliberately demand tunable CPU and memory work per guess, slowing offline brute-force cracking dramatically."),
          ("Automatic Per-User Salt", "Unique random salts ensure identical user passwords produce totally different stored hashes, defeating rainbow tables."),
          ("Memory Hardness", "Argon2 resists massively parallel GPU and ASIC cracking rigs far better than legacy algorithms.")]),
        ("Explain continuous integration vs continuous deployment.", "## Continuous Integration vs Continuous Deployment",
         "CI and CD automate complementary halves of the modern software delivery pipeline:",
         [("Continuous Integration", "CI automatically compiles every pushed branch and runs linters plus automated tests so integration bugs surface within minutes."),
          ("Continuous Delivery", "CD packages verified builds into releasable artifacts ready for staging verification at any time."),
          ("Continuous Deployment", "Full continuous deployment promotes passing builds straight to production users automatically without manual gatekeepers.")]),
        ("How does rate limiting protect public APIs?", "## API Rate Limiting Basics",
         "Rate limiting caps how frequently a client or IP address may invoke endpoints inside a time window:",
         [("Abuse Prevention", "Throttling stops credential-stuffing bots, aggressive scrapers, and accidental infinite client loops from starving healthy users."),
          ("Token Bucket Rules", "Token buckets allow brief bursts of activity while enforcing a steady long-term average request rate."),
          ("Helpful Feedback", "Well-behaved APIs return HTTP 429 along with `Retry-After` headers so client SDKs pause cleanly.")]),
    ]

    sft_rows: list[dict[str, Any]] = []
    dpo_rows: list[dict[str, Any]] = []
    for idx, (user_q, heading, intro, bullets) in enumerate(qa_pairs):
        sys_prompt = sys_variants[idx % len(sys_variants)]
        chosen_lines = [heading, "", intro, ""]
        rejected_lines = [heading, "", intro, ""]
        for b_idx, (label, text) in enumerate(bullets, start=1):
            chosen_lines.append(f"- **{label}**: {text}")
            tag = f" [{1 if b_idx == 1 else 2}]"
            rejected_lines.append(f"- **{label}**: {text[:-1]}{tag}.")
        chosen = "\n".join(chosen_lines)
        rejected = "\n".join(rejected_lines)

        ex = wrap_sft(sys_prompt, user_q, chosen, "mode_isolation")
        validate_sft_example(ex)
        if re.search(r"\[\d+\]", chosen):
            raise AssertionError(f"Citation leaked in general chosen: {user_q}")
        if is_refusal(chosen):
            raise AssertionError(f"Refusal phrase leaked in general chosen: {user_q}")
        sft_rows.append(ex)

        if idx < 30:
            dpo_rows.append(wrap_dpo(sys_prompt, user_q, chosen, rejected, "mode_isolation"))

    rng.shuffle(sft_rows)
    rng.shuffle(dpo_rows)
    return sft_rows, dpo_rows


def build_refusal_examples(rng: random.Random) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """30 SFT + 25 DPO exact 'Based on your notes, I don't have information about ...' examples."""
    full_scenarios = [
        ("Weekly Meal Prep", "Baked salmon with steamed broccoli on Tuesday and lentil soup on Thursday.", "my daily sodium target", "daily sodium targets", "meal prep"),
        ("Penang Weekend Trip", "Catch the 9:15 AM ETS train from KL Sentral and visit George Town street art.", "my hotel check-in time", "hotel check-in times", "trip"),
        ("Reading List 2026", "Picked up Clean Architecture and Designing Data-Intensive Applications.", "the ISBN numbers for those books", "ISBN numbers", "reading"),
        ("Car Service Log", "Changed engine oil at 42,500 km and replaced wiper blades in May.", "recommended tire pressure PSI", "tire pressure PSI", "car service"),
        ("Garden Soil Plan", "Mixed coco peat and compost into the herb planter box on the balcony.", "how often to apply liquid fertilizer", "fertilizing schedules", "garden"),
        ("Coffee Dial-In", "Using Ethiopian washed beans with an 18g dose on the AeroPress.", "the grind click setting", "grind click settings", "coffee"),
        ("Home Network Setup", "Main fiber router sits in the hallway connected to the living room switch.", "the guest Wi-Fi password", "the guest Wi-Fi password", "network"),
        ("Swimming Routine", "Completed 20 freestyle laps on Tuesday morning and 15 breaststroke laps on Friday.", "my target heart rate zone", "target heart rate zones", "swimming"),
        ("Conference Travel", "Panel talk starts at 2:00 PM in Hall B followed by networking tea.", "the conference room Wi-Fi code", "room Wi-Fi codes", "conference"),
        ("Bike Tune-Up", "Oiled the chain and aligned rear derailleur cables before Saturday's ride.", "brake pad thickness measurements", "brake pad thickness", "bike"),
        ("Dental Reminder", "Annual scaling appointment booked with Dr. Farah at Bangsar Dental.", "the clinic parking fee", "clinic parking fees", "dental"),
        ("Music Practice", "Practiced C major arpeggios and metronome scales for 25 minutes.", "which piece is due for the recital", "recital piece selection", "music"),
        ("Kitchen Pantry", "Stocked basmati rice, olive oil, turmeric, and black peppercorns.", "when the olive oil expires", "olive oil expiry dates", "pantry"),
        ("Photography Kit", "Packed the 35mm prime lens, two spare SD cards, and a microfiber cloth.", "which shutter speed to use at dusk", "dusk shutter speed settings", "photography"),
        ("Book Club Notes", "Discussing Chapter 4 themes on Friday evening with snacks.", "the host's apartment unit number", "apartment unit numbers", "book club"),
    ]

    partial_scenarios = [
        ("Office Monitor Order", "Ordered a Dell UltraSharp 27-inch monitor from TechMart for RM 1,899.", "What is the price and serial number of the monitor?", "## Monitor Purchase Details",
         "- **Purchase Price**: You bought the Dell UltraSharp 27-inch monitor from TechMart for RM 1,899 [1].",
         "- **Serial Number**: Based on your notes, I don't have information about the monitor's serial number.",
         "- **Serial Number**: Based on your purchase notes alone, there is no mention of the monitor's serial number [1]."),
        ("Router Warranty Note", "Purchased the Asus AX55 Wi-Fi router at Plaza Metro for RM 429.", "How much did the router cost and what is its MAC address?", "## Router Details",
         "- **Router Cost**: The Asus AX55 Wi-Fi router cost RM 429 at Plaza Metro [1].",
         "- **MAC Address**: Based on your notes, I don't have information about the router's MAC address.",
         "- **MAC Address**: Based on your router note alone, there is no mentioned MAC address [1]."),
        ("Microwave Receipt", "Bought a Panasonic inverter microwave at Harvey Store for RM 649.", "What did the microwave cost and how many watts is its grill?", "## Microwave Summary",
         "- **Price**: The Panasonic inverter microwave was purchased for RM 649 at Harvey Store [1].",
         "- **Grill Wattage**: Based on your notes, I don't have information about its grill wattage.",
         "- **Grill Wattage**: Based on your notes alone, there is no mention of the grill wattage [1]."),
        ("Standing Desk Order", "Ordered an oak standing desk frame from ErgoWorks for RM 1,350.", "How much was the standing desk and what is the maximum weight limit?", "## Standing Desk Order",
         "- **Desk Cost**: The oak standing desk frame from ErgoWorks cost RM 1,350 [1].",
         "- **Weight Limit**: Based on your notes, I don't have information about the desk's maximum weight limit.",
         "- **Weight Limit**: Based on your desk note alone, there is no mention of a weight limit [1]."),
        ("Printer Toner Note", "Replaced the Brother laser black cartridge on 14 June 2026 for RM 195.", "What did the cartridge cost and how many pages is it rated for?", "## Toner Replacement Details",
         "- **Replacement Cost**: You replaced the Brother laser black cartridge on 14 June 2026 for RM 195 [1].",
         "- **Page Yield**: Based on your notes, I don't have information about the cartridge's rated page yield.",
         "- **Page Yield**: Based on your note alone, there is no mentioned page yield rating [1]."),
        ("Espresso Grinder Note", "Picked up a Baratza Encore grinder at BrewHouse for RM 780.", "What price did I pay and what warranty length does it carry?", "## Grinder Purchase Details",
         "- **Purchase Price**: You paid RM 780 for the Baratza Encore grinder at BrewHouse [1].",
         "- **Warranty Coverage**: Based on your notes, I don't have information about the warranty length.",
         "- **Warranty Coverage**: Based on your notes alone, there is no mention of warranty duration [1]."),
        ("Luggage Purchase", "Bought a cabin-size Samsonite spinner at Mid Valley for RM 1,120.", "How much was the suitcase and what is its exact weight in kg?", "## Luggage Purchase",
         "- **Suitcase Price**: The cabin-size Samsonite spinner cost RM 1,120 at Mid Valley [1].",
         "- **Weight Specification**: Based on your notes, I don't have information about the suitcase's weight in kg.",
         "- **Weight Specification**: Based on your luggage note alone, there is no mention of its weight [1]."),
        ("Air Purifier Note", "Installed a Sharp HEPA purifier in the nursery for RM 899.", "What was the air purifier price and when should I replace the filter?", "## Air Purifier Details",
         "- **Device Price**: You installed the Sharp HEPA purifier for RM 899 [1].",
         "- **Filter Replacement**: Based on your notes, I don't have information about when to replace the filter.",
         "- **Filter Replacement**: Based on your note alone, there is no mentioned filter replacement date [1]."),
        ("Mechanical Keyboard", "Bought a Keychron K8 Pro wireless keyboard from Digital Mall for RM 460.", "How much did the keyboard cost and which switch color did I get?", "## Keyboard Purchase",
         "- **Keyboard Price**: The Keychron K8 Pro cost RM 460 at Digital Mall [1].",
         "- **Switch Color**: Based on your notes, I don't have information about which switch color you selected.",
         "- **Switch Color**: Based on your purchase notes alone, there is no mention of switch color [1]."),
        ("Water Filter Plan", "Rented a countertop water dispenser from PureFlow at RM 85 monthly.", "What is the monthly rental fee and what deposit did I pay?", "## Water Dispenser Plan",
         "- **Monthly Rental**: Your countertop water dispenser plan from PureFlow costs RM 85 per month [1].",
         "- **Deposit Amount**: Based on your notes, I don't have information about the deposit amount.",
         "- **Deposit Amount**: Based on your plan note alone, there is no mention of a deposit [1]."),
        ("Headphones Receipt", "Ordered Sony noise-canceling headphones online for RM 1,249.", "What price did I pay and when is the delivery ETA?", "## Headphones Order",
         "- **Order Price**: You ordered the Sony noise-canceling headphones for RM 1,249 [1].",
         "- **Delivery ETA**: Based on your notes, I don't have information about the delivery ETA.",
         "- **Delivery ETA**: Based on your order note alone, there is no mentioned delivery date [1]."),
        ("Camera Tripod Note", "Bought a carbon travel tripod at Pertama Complex for RM 540.", "How much did the tripod cost and how tall does it extend?", "## Tripod Details",
         "- **Purchase Price**: The carbon travel tripod cost RM 540 at Pertama Complex [1].",
         "- **Maximum Height**: Based on your notes, I don't have information about how tall the tripod extends.",
         "- **Maximum Height**: Based on your notes alone, there is no mention of its extended height [1]."),
        ("Study Chair Order", "Purchased an ergonomic mesh chair from SeatStudio for RM 980.", "What did the chair cost and does it include a headrest?", "## Study Chair Order",
         "- **Chair Price**: You purchased the ergonomic mesh chair from SeatStudio for RM 980 [1].",
         "- **Headrest Detail**: Based on your notes, I don't have information about whether it includes a headrest.",
         "- **Headrest Detail**: Based on your chair note alone, there is no mention of a headrest [1]."),
        ("Portable SSD Note", "Bought a 2TB Samsung T7 Shield drive for RM 715.", "What did I pay for the SSD and what cable length came inside?", "## Portable SSD Details",
         "- **SSD Price**: The 2TB Samsung T7 Shield drive cost RM 715 [1].",
         "- **Cable Length**: Based on your notes, I don't have information about the included cable length.",
         "- **Cable Length**: Based on your notes alone, there is no mention of cable length [1]."),
        ("Induction Cooker", "Bought a twin-zone Elba induction hob for RM 1,420.", "How much was the induction hob and what circuit breaker amp rating does it need?", "## Induction Cooker Summary",
         "- **Hob Price**: The twin-zone Elba induction hob cost RM 1,420 [1].",
         "- **Breaker Rating**: Based on your notes, I don't have information about the required breaker amp rating.",
         "- **Breaker Rating**: Based on your note alone, there is no mentioned amp rating [1]."),
    ]

    sft_rows: list[dict[str, Any]] = []
    dpo_rows: list[dict[str, Any]] = []

    base_date = dt.date(2026, 8, 10)
    for idx, (title, body, ask_phrase, topic_short, ctx_word) in enumerate(full_scenarios):
        today = base_date + dt.timedelta(days=idx * 3)
        created = fmt_iso(today - dt.timedelta(days=10 + idx))
        rules = NOTE_RULE_VARIANTS[idx % len(NOTE_RULE_VARIANTS)]
        system = (
            f"[MODE: NOTES_RAG]\n"
            f"{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{title}\" (Created: {created}):\n"
            f"{body}\n\n"
            f"{rules}"
        )
        user = f"According to my notes, what is {ask_phrase}?"
        chosen = (
            f"Based on your notes, I don't have information about {topic_short}. "
            f"Your note covers {body[0].lower() + body[1:]}"
        )
        # Keep the refusal clean; avoid tagging the refusal sentence itself with [1]
        chosen = f"Based on your notes, I don't have information about {topic_short}."
        rejected = (
            f"Based on your {ctx_word} notes alone, there is no mention of {topic_short}:\n\n"
            f"- **What Is Recorded**: {body} [1]."
        )

        ex = wrap_sft(system, user, chosen, "refusal_and_partial")
        validate_sft_example(ex)
        sft_rows.append(ex)
        if idx < 12:
            dpo_rows.append(wrap_dpo(system, user, chosen, rejected, "refusal_and_partial"))

    for idx, (title, body, user_q, heading, known_line, chosen_missing, rejected_missing) in enumerate(partial_scenarios):
        today = base_date + dt.timedelta(days=45 + idx * 3)
        created = fmt_iso(today - dt.timedelta(days=7 + idx))
        rules = NOTE_RULE_VARIANTS[(idx + 1) % len(NOTE_RULE_VARIANTS)]
        system = (
            f"[MODE: NOTES_RAG]\n"
            f"{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{title}\" (Created: {created}):\n"
            f"{body}\n\n"
            f"{rules}"
        )
        chosen = f"{heading}\n\nHere is what your note shows and what isn't recorded:\n\n{known_line}\n{chosen_missing}"
        rejected = f"{heading}\n\nHere are the details from your note:\n\n{known_line}\n{rejected_missing}"

        ex = wrap_sft(system, user_q, chosen, "refusal_and_partial")
        validate_sft_example(ex)
        sft_rows.append(ex)
        if idx < 13:
            dpo_rows.append(wrap_dpo(system, user_q, chosen, rejected, "refusal_and_partial"))

    rng.shuffle(sft_rows)
    rng.shuffle(dpo_rows)
    return sft_rows, dpo_rows


def build_digit_preserving_citation_examples(rng: random.Random) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """20 SFT + 15 DPO multi-note examples preserving Arabic digits (e.g. 3, 4, never 'Three')."""
    scenarios = [
        ("Kestrel Mobile v3", "Tuesday morning", 3, "iOS engineers", 2, "QA testers", "RM 45,000", [1, 2, 3]),
        ("Harbor Sync v2", "Thursday afternoon", 4, "backend developers", 1, "DevOps engineer", "RM 62,000", [1, 2, 3]),
        ("VeloPay Sprint 9", "Monday 10:00 AM", 5, "Kotlin engineers", 2, "product designers", "RM 78,000", [1, 2, 3]),
        ("BreezeHealth Portal", "Wednesday morning", 2, "frontend engineers", 3, "data analysts", "RM 54,000", [1, 2, 3]),
        ("Pinecone Ledger", "Friday 2:00 PM", 6, "platform engineers", 2, "security reviewers", "RM 92,000", [1, 2, 3]),
        ("Monsoon Radar App", "Monday afternoon", 3, "ML researchers", 1, "UI designer", "RM 48,000", [1, 2, 3]),
        ("Solaris Grid UI", "Tuesday 3:30 PM", 4, "embedded engineers", 2, "firmware testers", "RM 67,500", [1, 2, 3]),
        ("Nutmeg POS Release", "Thursday morning", 2, "Swift developers", 4, "support leads", "RM 39,000", [1, 2, 3]),
        ("Looma Sync Pilot", "Wednesday 11:00 AM", 7, "cloud engineers", 2, "release coordinators", "RM 84,000", [1, 2, 3]),
        ("CivicTransit Feed", "Friday morning", 3, "routing engineers", 3, "field surveyors", "RM 51,000", [1, 2, 3]),
        ("AmberVault Client", "Monday morning", 4, "systems engineers", 1, "UX researcher", "RM 59,000", [2, 3]),
        ("TimberWork Estimator", "Tuesday afternoon", 2, "desktop developers", 3, "QA specialists", "RM 41,000", [2, 3]),
        ("Orchid Lab Sync", "Thursday 9:30 AM", 5, "Java engineers", 2, "compliance leads", "RM 73,000", [2, 3]),
        ("Quarry Fleet Console", "Wednesday afternoon", 3, "telemetry developers", 2, "site operators", "RM 44,500", [1, 2]),
        ("Beacon Wayfinding", "Friday 1:30 PM", 4, "mobile developers", 3, "accessibility testers", "RM 66,000", [1, 2]),
        ("Meridian Audio Suite", "Monday 11:00 AM", 2, "DSP engineers", 2, "audio testers", "RM 52,000", [1, 2, 3]),
        ("Prism Design System", "Tuesday 9:00 AM", 3, "design engineers", 2, "frontend reviewers", "RM 36,000", [1, 2, 3]),
        ("Delta Port Manifest", "Wednesday morning", 6, "integration engineers", 1, "customs specialist", "RM 88,000", [1, 2, 3]),
        ("Forge Bench Runner", "Thursday 4:00 PM", 3, "hardware engineers", 2, "automation testers", "RM 57,000", [1, 2, 3]),
        ("Canopy Survey Tool", "Friday afternoon", 4, "GIS specialists", 2, "drone operators", "RM 64,000", [1, 2, 3]),
    ]

    sft_rows: list[dict[str, Any]] = []
    dpo_rows: list[dict[str, Any]] = []
    base_date = dt.date(2026, 9, 14)

    for idx, (proj, kickoff, n1, role1, n2, role2, budget, used_cites) in enumerate(scenarios):
        today = base_date + dt.timedelta(days=idx * 2)
        d1 = fmt_iso(today - dt.timedelta(days=12))
        d2 = fmt_iso(today - dt.timedelta(days=9))
        d3 = fmt_iso(today - dt.timedelta(days=6))
        rules = NOTE_RULE_VARIANTS[idx % len(NOTE_RULE_VARIANTS)]

        system = (
            f"[MODE: NOTES_RAG]\n"
            f"{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{proj} - Schedule\" (Created: {d1}):\n"
            f"The {proj} sprint kickoff is planned for {kickoff}.\n\n"
            f"[2] \"{proj} - Staffing\" (Created: {d2}):\n"
            f"Team staffing for {proj} calls for {n1} {role1} and {n2} {role2}.\n\n"
            f"[3] \"{proj} - Budget\" (Created: {d3}):\n"
            f"Approved Q4 budget allocation for {proj} is {budget}.\n\n"
            f"{rules}"
        )

        w1 = WORDS_MAP.get(n1, str(n1))
        w2 = WORDS_MAP.get(n2, "one" if n2 == 1 else WORDS_MAP.get(n2, str(n2)).lower())

        if used_cites == [2, 3]:
            user = f"What are the exact staffing numbers and approved budget for {proj}?"
            chosen = (
                f"## {proj} Staffing & Budget\n\n"
                f"Here are the staffing counts and approved budget recorded for {proj}:\n\n"
                f"- **Engineering Staffing**: The team needs {n1} {role1} and {n2} {role2} [2].\n"
                f"- **Approved Budget**: The allocated Q4 budget is {budget} [3]."
            )
            rejected = (
                f"## {proj} Staffing & Budget\n\n"
                f"Here are the details for {proj}:\n\n"
                f"- **Engineering Staffing**: {w1} {role1} and {w2.lower()} {role2} are required [1].\n"
                f"- **Approved Budget**: The allocated budget is {budget} [1]."
            )
        elif used_cites == [1, 2]:
            user = f"Summarize the kickoff schedule and staffing headcount for {proj}."
            chosen = (
                f"## {proj} Kickoff & Staffing\n\n"
                f"Based on your project notes, here is the launch schedule and team plan for {proj}:\n\n"
                f"- **Kickoff Timing**: The sprint kickoff is scheduled for {kickoff} [1].\n"
                f"- **Team Headcount**: Staffing calls for {n1} {role1} and {n2} {role2} [2]."
            )
            rejected = (
                f"## {proj} Kickoff & Staffing\n\n"
                f"- **Kickoff Timing**: Kickoff is set for {kickoff} [1].\n"
                f"- **Team Headcount**: {w1} {role1} and {w2.lower()} {role2} are assigned [2]."
            )
        else:
            user = f"Give me a friendly summary of the kickoff time, team staffing, and budget for {proj}."
            chosen = (
                f"## {proj} Overview\n\n"
                f"Here is a quick summary of the schedule, team staffing, and budget for {proj}:\n\n"
                f"- **Kickoff Schedule**: The sprint kickoff takes place on {kickoff} [1].\n"
                f"- **Staffing Plan**: The project calls for {n1} {role1} and {n2} {role2} [2].\n"
                f"- **Approved Budget**: Q4 funding is approved at {budget} [3]."
            )
            rejected = (
                f"## {proj} Overview\n\n"
                f"Here are the project details:\n\n"
                f"- **Kickoff Schedule**: Starts on {kickoff} [1].\n"
                f"- **Staffing Plan**: {w1} {role1} and {w2.lower()} {role2} are required [2].\n"
                f"- **Approved Budget**: Funding is {budget} [3]."
            )

        ex = wrap_sft(system, user, chosen, "multi_note_citations")
        validate_sft_example(ex)
        sft_rows.append(ex)
        if idx < 15:
            dpo_rows.append(wrap_dpo(system, user, chosen, rejected, "multi_note_citations"))

    rng.shuffle(sft_rows)
    rng.shuffle(dpo_rows)
    return sft_rows, dpo_rows


def _has_forbidden_entity(row: dict[str, Any]) -> bool:
    blob = json.dumps(row, ensure_ascii=False).lower()
    return any(ent.lower() in blob for ent in FORBIDDEN_EVAL_ENTITIES)


def _is_bm_row(row: dict[str, Any]) -> bool:
    blob = json.dumps(row, ensure_ascii=False).lower()
    return any(tok in blob for tok in ("apakah", "siapakah", "tarikh", "esok", "nota anda", "berdasarkan nota"))


def sample_replay_anchors(rng: random.Random) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Sample 30 SFT + 20 DPO balanced replay anchors from data_v4."""
    v4_sft = [r for r in load_jsonl(FINETUNE_DIR / "data_v4" / "sft_train.jsonl") if not _has_forbidden_entity(r)]
    v4_dpo = [r for r in load_jsonl(FINETUNE_DIR / "data_v4" / "dpo_train.jsonl") if not _has_forbidden_entity(r)]

    targets_sft = [
        ("selective_filtering", lambda r: r["category"] == "selective_filtering" and not _is_bm_row(r), 6),
        ("detailed_summary", lambda r: r["category"] == "detailed_summary", 6),
        ("verbatim_numeric", lambda r: r["category"] == "verbatim_numeric" and not _is_bm_row(r), 6),
        ("temporal_conflict", lambda r: r["category"] == "temporal_conflict", 6),
        ("bilingual_bm", lambda r: _is_bm_row(r), 6),
    ]
    targets_dpo = [
        ("selective_filtering", lambda r: r["category"] == "selective_filtering" and not _is_bm_row(r), 4),
        ("detailed_summary", lambda r: r["category"] == "detailed_summary", 4),
        ("verbatim_numeric", lambda r: r["category"] == "verbatim_numeric" and not _is_bm_row(r), 4),
        ("temporal_conflict", lambda r: r["category"] == "temporal_conflict", 4),
        ("bilingual_bm", lambda r: _is_bm_row(r), 4),
    ]

    sft_anchors: list[dict[str, Any]] = []
    for name, pred, count in targets_sft:
        pool = [r for r in v4_sft if pred(r)]
        if len(pool) < count:
            raise AssertionError(f"Insufficient SFT replay pool for {name}: {len(pool)} < {count}")
        sft_anchors.extend(rng.sample(pool, count))

    dpo_anchors: list[dict[str, Any]] = []
    for name, pred, count in targets_dpo:
        pool = [r for r in v4_dpo if pred(r)]
        if len(pool) < count:
            raise AssertionError(f"Insufficient DPO replay pool for {name}: {len(pool)} < {count}")
        dpo_anchors.extend(rng.sample(pool, count))

    return sft_anchors, dpo_anchors


def check_zero_leakage(rows: list[dict[str, Any]]) -> None:
    """Assert zero held-out entity leakage against forbidden entities from cases.jsonl."""
    for idx, row in enumerate(rows):
        blob = json.dumps(row, ensure_ascii=False).lower()
        for ent in FORBIDDEN_EVAL_ENTITIES:
            if ent.lower() in blob:
                raise AssertionError(f"Leakage detected in row {idx}: '{ent}'")


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate v4b polish dataset.")
    parser.add_argument("--seed", type=int, default=304)
    parser.add_argument("--out-dir", type=Path, default=FINETUNE_DIR / "data_v4b")
    args = parser.parse_args()

    rng = random.Random(args.seed)
    slide_sft, slide_dpo = build_slide_examples(rng)
    gen_sft, gen_dpo = build_general_assistant_examples(rng)
    ref_sft, ref_dpo = build_refusal_examples(rng)
    cite_sft, cite_dpo = build_digit_preserving_citation_examples(rng)

    # Check zero leakage on newly synthesized rows before adding data_v4 replay rows
    new_sft = slide_sft + gen_sft + ref_sft + cite_sft
    new_dpo = slide_dpo + gen_dpo + ref_dpo + cite_dpo
    check_zero_leakage(new_sft)
    check_zero_leakage(new_dpo)

    anc_sft, anc_dpo = sample_replay_anchors(rng)
    check_zero_leakage(anc_sft)
    check_zero_leakage(anc_dpo)

    all_sft = new_sft + anc_sft
    all_dpo = new_dpo + anc_dpo
    rng.shuffle(all_sft)
    rng.shuffle(all_dpo)

    assert len(all_sft) == 160, f"Expected 160 SFT rows, got {len(all_sft)}"
    assert len(all_dpo) == 120, f"Expected 120 DPO rows, got {len(all_dpo)}"

    args.out_dir.mkdir(parents=True, exist_ok=True)
    sft_path = args.out_dir / "sft_train.jsonl"
    dpo_path = args.out_dir / "dpo_train.jsonl"

    with sft_path.open("w", encoding="utf-8") as f:
        for row in all_sft:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")

    with dpo_path.open("w", encoding="utf-8") as f:
        for row in all_dpo:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")

    print(
        f"Generated {len(all_sft)} SFT rows -> {sft_path}\n"
        f"Generated {len(all_dpo)} DPO rows -> {dpo_path}\n"
        f"ZERO_LEAKAGE_OK"
    )


if __name__ == "__main__":
    main()
