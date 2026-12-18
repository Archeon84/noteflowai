"""Zero-leakage synthetic SFT + DPO dataset generator for NoteFlowAI Qwen3.5-0.8B.

Specifically targets all 5 baseline failure clusters while preserving all NoteFlowAI modes:
  1. [N] inline citations on every supported statement (single & multi-note)
  2. Modified:/Created: temporal conflict resolution (newer note supersedes older)
  3. Relative date resolution ("tomorrow", "yesterday", "2 days ago", "esok") via
     [TEMPORAL CONTEXT] + note timestamps, and metadata vs content date separation
  4. Unbolded verbatim EN & Bahasa Melayu dates, Malaysian NRICs, phones, codes, amounts
  5. Honest full & partial refusals ("Based on your notes, I don't have information about ...")
  6. Mode isolation (GENERAL_ASSISTANT without [N]/refusals; WEB_RAG with [N], zero URLs)
  7. Structured protocols (CREATE_NOTE zero-preamble, NO_CREATE_NOTE near-miss, SLIDE N:, OCR)

All entities, names, dates, NRICs, cities, and scenarios are strictly disjoint from
tools/rag_eval/cases.jsonl so the 29-case golden benchmark remains 100% held-out.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import random
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "rag_eval"))
from grader import BOLD_DIGIT_RE, CITATION_RE, RAW_URL_RE, is_refusal, parse_create_note, parse_slide_outline  # noqa: E402

EN_MONTHS = [
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
]
BM_MONTHS = [
    "Januari", "Februari", "Mac", "April", "Mei", "Jun",
    "Julai", "Ogos", "September", "Oktober", "November", "Disember",
]

# Strictly disjoint from cases.jsonl entities
FIRST_NAMES = [
    "Nurul Izzati", "Ahmad Danish", "Siti Aisyah", "Farah Nadia", "Imran Zaki",
    "Hafizuddin Ali", "Alya Sofea", "Daniel Lim", "Priya Nair", "Kevin Tan",
    "Nabilah Huda", "Syafiq Azman", "Mei Ling Chong", "Arjun Subramaniam",
    "Zainab Omar", "Faizal Hakim", "Hannah Wong", "Irfan Rosli", "Liyana Kamal",
    "Ramesh Kumar", "Yasmin Farid", "Adam Iskandar", "Chong Wei Jie", "Safiyya Noor",
]
ROLES = ["Eldest Daughter", "Youngest Son", "Spouse", "Mother", "Brother", "Sister", "Colleague", "Mentor"]
CITIES = [
    "Kuching", "Kota Kinabalu", "Ipoh", "Melaka", "Johor Bahru", "Seremban",
    "Kuantan", "Alor Setar", "Cyberjaya", "Subang Jaya", "Petaling Jaya", "Kajang",
]
BANKS = ["CIMB", "Public Bank", "RHB", "Hong Leong Bank", "Bank Islam", "AmBank"]
PROJECTS = [
    "Aurora Sync", "Atlas Mobile", "Vortex API", "Pulse Dashboard", "Orion Edge",
    "Harbor Pay", "Beacon Search", "Nimbus Docs", "Zephyr Core", "Solstice UI",
]
ITEMS_MISSING = [
    ("passport number", "passport number"),
    ("blood type", "blood type"),
    ("emergency contact email", "emergency contact email"),
    ("vehicle plate number", "vehicle plate number"),
    ("tax file number", "tax file number"),
    ("warranty expiry date", "warranty expiry date"),
    ("membership tier", "membership tier"),
    ("parking bay number", "parking bay number"),
]

# Multiple prompt phrasing variants (both full NoteFlowAI style and compact style)
NOTE_RULE_VARIANTS = [
    (
        "Rules: Ground strictly in evidence using warm, friendly natural English. "
        "Place [N] after each supported statement. Copy dates, numbers, and IDs verbatim without bolding digits. "
        "If notes conflict, prioritize the more recent Modified/Created date and explain the update. "
        "Resolve relative dates using [TEMPORAL CONTEXT] and note timestamps. "
        "Include ONLY the specific people, roles, or items asked for. "
        "If missing, reply: \"Based on your notes, I don't have information about [topic].\""
    ),
    (
        "=== STRICT OFFLINE RAG RULES ===\n"
        "1. FACTUAL GROUNDING: Answer strictly from RETRIEVED NOTE EVIDENCE in warm, friendly, natural English. Include ONLY the specific people, roles, or items asked for; omit unrequested entries.\n"
        "2. CITATIONS: Place [1] or [2] immediately after each supported statement.\n"
        "3. TEMPORAL & CONFLICTS: Prefer the newer Modified/Created note, resolve relative dates, and explain updates clearly.\n"
        "4. VERBATIM NUMBERS/DATES: Copy dates (EN/BM), NRICs, phones, and amounts verbatim without wrapping digits in **bold**.\n"
        "5. HONEST REFUSAL: For missing info, state: \"Based on your notes, I don't have information about [topic].\""
    ),
    (
        "=== OFFLINE RAG RULES ===\n"
        "- Answer strictly from the retrieved notes in friendly, clear natural English (or match the user's language). Include ONLY the specific people, roles, or items asked for; omit unrequested entries.\n"
        "- Start with a helpful opening sentence, then explain relevant details using ## headings, complete-sentence bullets, and inline [N] citations.\n"
        "- If missing, reply: \"Based on your notes, I don't have information about [topic].\"\n"
        "- Copy dates, IC/NRICs, and codes verbatim without asterisks around digits. Don't confuse ICs or timestamps with content dates.\n"
        "- If notes conflict, prefer the latest Modified date and explain the update."
    ),
]


def fmt_dmy(d: dt.date, bm: bool = False) -> str:
    months = BM_MONTHS if bm else EN_MONTHS
    return f"{d.day} {months[d.month - 1]} {d.year}"


def fmt_iso(d: dt.date) -> str:
    return d.strftime("%Y-%m-%d")


def make_nric(rng: random.Random, dob: dt.date) -> str:
    pb = rng.choice(["01", "02", "03", "04", "05", "06", "07", "08", "10", "12", "14", "16"])
    tail = f"{rng.randint(1000, 9999)}"
    return f"{dob.strftime('%y%m%d')}-{pb}-{tail}"


def make_phone(rng: random.Random, mobile: bool = False) -> str:
    if mobile:
        prefix = rng.choice(["011", "013", "014", "016", "017", "018", "019"])
        return f"{prefix}-{rng.randint(2000000, 9999999)}"
    area = rng.choice(["03", "04", "05", "06", "07", "082", "088"])
    return f"{area}-{rng.randint(2000, 9999)}-{rng.randint(1000, 9999)}"


def rand_date(rng: random.Random, start_year: int = 1965, end_year: int = 2024) -> dt.date:
    start = dt.date(start_year, 1, 1)
    end = dt.date(end_year, 12, 28)
    return start + dt.timedelta(days=rng.randint(0, (end - start).days))


def make_temporal_header(today: dt.date) -> str:
    return f"[TEMPORAL CONTEXT] Today is {today.strftime('%A')}, {fmt_dmy(today, bm=False)}."


def wrap_sft(system: str, user: str, assistant: str, category: str) -> dict[str, Any]:
    return {
        "category": category,
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
            {"role": "assistant", "content": assistant},
        ],
    }


def wrap_dpo(system: str, user: str, chosen: str, rejected: str, category: str) -> dict[str, Any]:
    return {
        "category": category,
        "prompt": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
        "chosen": [{"role": "assistant", "content": chosen}],
        "rejected": [{"role": "assistant", "content": rejected}],
    }


# ---------------------------------------------------------------------------
# Generators for each NoteFlowAI skill cluster
# ---------------------------------------------------------------------------

def gen_verbatim_numeric(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    today = rand_date(rng, 2025, 2026)
    created = today - dt.timedelta(days=rng.randint(30, 300))
    modified = created + dt.timedelta(days=rng.randint(1, 25))
    rules = rng.choice(NOTE_RULE_VARIANTS)

    variant = rng.choice(["family_bilingual", "phone_pair", "invoice_code", "pin_zeros", "bank_rent_bm"])
    if variant == "family_bilingual":
        p1, p2 = rng.sample(FIRST_NAMES, 2)
        r1, r2 = rng.sample(ROLES, 2)
        d1 = rand_date(rng, 1970, 2021)
        d2 = rand_date(rng, 1970, 2021)
        bm1 = rng.choice([True, False])
        bm2 = not bm1
        s1, s2 = fmt_dmy(d1, bm=bm1), fmt_dmy(d2, bm=bm2)
        ic1, ic2 = make_nric(rng, d1), make_nric(rng, d2)
        ask_ic = rng.choice([True, False])

        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Household Directory\" (Created: {fmt_iso(created)}, Modified: {fmt_iso(modified)}):\n"
            f"{p1} - {r1}\n- {s1}\n- {ic1}\n\n"
            f"{p2} - {r2}\n- {s2}\n- {ic2}\n\n{rules}"
        )
        if ask_ic:
            user = f"What is {p2}'s IC number and birthday?"
            chosen = (
                f"## {p2}\n\n"
                f"Here are the recorded details for {p2} from your household directory note:\n\n"
                f"- **IC Number**: Their recorded identification number is {ic2} [1].\n"
                f"- **Birthday**: Their birthday is on {s2} [1]."
            )
            bad_s2 = fmt_dmy(d2, bm=not bm2)
            rejected = rng.choice([
                f"{p2}'s IC number is **{ic2}** and birthday is **{bad_s2}**.",
                f"Based on the note modified on {fmt_iso(modified)}, {p2}'s birthday is {bad_s2} and IC is {ic1}.",
            ])
        else:
            user = f"What are the birthdays of {p1} and {p2}?"
            chosen = (
                f"## Birthdays\n\n"
                f"Based on your household directory note, here are the birthdays you asked for:\n\n"
                f"- **{p1}**: Their birthday is on {s1} [1].\n"
                f"- **{p2}**: Their birthday is on {s2} [1]."
            )
            bad_s2 = fmt_dmy(d2, bm=False) if bm2 else f"**{s2}**"
            rejected = f"Here are their birthdays:\n- **{p1}**: **{s1}**\n- **{p2}**: {bad_s2}"

    elif variant == "phone_pair":
        person = rng.choice(FIRST_NAMES)
        city = rng.choice(CITIES)
        office = make_phone(rng, mobile=False)
        mobile = make_phone(rng, mobile=True)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Medical Contacts\" (Created: {fmt_iso(created)}):\n"
            f"Dr. {person} - Specialist Clinic {city}\n"
            f"Office Phone: {office}\nEmergency Mobile: {mobile}\n\n{rules}"
        )
        user = f"What is the office phone number for Dr. {person}'s clinic?"
        chosen = (
            f"## Clinic Contact\n\n"
            f"According to your medical contact notes, you can reach Dr. {person}'s clinic in {city} directly at their office line:\n\n"
            f"- **Dr. {person} (Office Phone)**: The clinic's office phone number is {office} [1]."
        )
        rejected = rng.choice([
            f"The clinic phone number is **{office}**.",
            f"The phone number is {mobile}.",
        ])

    elif variant == "invoice_code":
        inv_id = f"INV-{today.year}-00{rng.randint(100, 999)}"
        amt = f"{rng.randint(1, 9)},{rng.randint(100, 999)}.{rng.choice(['00', '25', '50', '75'])}"
        due = fmt_dmy(today + dt.timedelta(days=rng.randint(5, 25)), bm=False)
        vendor = rng.choice(["VeloCloud", "Apex Hosting", "Meridian IT", "Sentral Fiber"])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{vendor} Billing\" (Created: {fmt_iso(created)}):\n"
            f"Invoice ID: {inv_id}\nTotal Payable: RM {amt}\nDue Date: {due}\n\n{rules}"
        )
        user = f"What is the invoice ID and total payable amount for {vendor}?"
        chosen = (
            f"## {vendor} Invoice\n\n"
            f"Here are the billing details recorded in your {vendor} note:\n\n"
            f"- **Invoice ID**: The invoice reference number is {inv_id} [1].\n"
            f"- **Total Payable**: The total amount due is RM {amt} (due by {due}) [1]."
        )
        rejected = f"The invoice ID is {inv_id} and total payable is **RM {amt}**."

    elif variant == "pin_zeros":
        pin = f"00{rng.randint(100000, 999999)}"
        device = rng.choice(["Gate Keypad", "Safe Box", "NAS Backup", "Office Modem"])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{device} Access\" (Created: {fmt_iso(created)}):\n"
            f"Device: {device}\nAccess PIN: {pin}\n\n{rules}"
        )
        user = f"What is the access PIN for {device}?"
        chosen = (
            f"## {device}\n\n"
            f"Based on your access note, here is the PIN you saved for {device}:\n\n"
            f"- **Access PIN**: Use {pin} to unlock the {device} [1]."
        )
        rejected = f"The PIN is {pin.lstrip('0')}."

    else:  # bank_rent_bm
        city = rng.choice(CITIES)
        bank = rng.choice(BANKS)
        acct = "".join(str(rng.randint(0, 9)) for _ in range(12))
        rent = f"{rng.randint(1, 3)},{rng.randint(10, 95)}0"
        ev_date = fmt_dmy(rand_date(rng, 2025, 2026), bm=True)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Rekod Sewa {city}\" (Created: {fmt_iso(created)}):\n"
            f"Sewa bulanan unit di {city} ialah RM {rent} dan dibayar ke akaun {bank} {acct}. Tarikh mula kontrak: {ev_date}.\n\n{rules}"
        )
        if rng.choice([True, False]):
            user = f"What is the monthly rent in {city} and which {bank} account number do I pay to?"
            chosen = (
                f"## Rental Payment Details ({city})\n\n"
                f"Here are the rental payment details recorded for your unit in {city}:\n\n"
                f"- **Monthly Rent**: Your monthly rental payment is RM {rent} [1].\n"
                f"- **{bank} Account Number**: You should transfer payments to {bank} account {acct} [1]."
            )
            rejected = f"Your rent is **RM {rent}** to {bank} account [{acct}]."
        else:
            user = f"Bilakah tarikh mula kontrak sewa di {city} dan berapakah sewa bulanan?"
            chosen = (
                f"## Kontrak Sewa {city}\n\n"
                f"Berdasarkan rekod sewa anda bagi unit di {city}, berikut ialah maklumat kontrak:\n\n"
                f"- **Tarikh Mula Kontrak**: Kontrak sewa bermula pada {ev_date} [1].\n"
                f"- **Sewa Bulanan**: Bayaran sewa bulanan ialah RM {rent} [1]."
            )
            rejected = f"Tarikh mula kontrak ialah **{ev_date}** dan sewa bulanan ialah RM {rent}."

    return wrap_sft(system, user, chosen, "verbatim_numeric"), wrap_dpo(system, user, chosen, rejected, "verbatim_numeric")


def gen_multi_note_citations(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    today = rand_date(rng, 2025, 2026)
    d1 = today - dt.timedelta(days=rng.randint(10, 60))
    d2 = d1 + dt.timedelta(days=rng.randint(1, 5))
    d3 = d2 + dt.timedelta(days=rng.randint(1, 5))
    rules = rng.choice(NOTE_RULE_VARIANTS)

    if rng.choice([True, False]):
        # Synthesize across 2-3 notes
        proj = rng.choice(PROJECTS)
        day_name = rng.choice(["Monday", "Tuesday", "Wednesday", "Thursday"])
        eng_count = rng.randint(2, 6)
        qa_count = rng.randint(1, 3)
        budget = f"RM {rng.randint(15, 95)},000"
        use_three = rng.choice([True, False])

        ev = (
            f"[1] \"{proj} Kickoff\" (Created: {fmt_iso(d1)}):\n"
            f"The {proj} sprint kickoff is scheduled for {day_name} afternoon.\n\n"
            f"[2] \"{proj} Team\" (Created: {fmt_iso(d2)}):\n"
            f"{proj} requires {eng_count} backend engineers and {qa_count} QA engineers."
        )
        if use_three:
            ev += f"\n\n[3] \"{proj} Budget\" (Created: {fmt_iso(d3)}):\nApproved infrastructure budget is {budget}."
            user = f"Summarize {proj}'s kickoff day, staffing, and approved budget."
            chosen = (
                f"## {proj} Overview\n\n"
                f"Here is a quick summary of the schedule, staffing plan, and budget for {proj}:\n\n"
                f"- **Kickoff Schedule**: The sprint kickoff is set for {day_name} afternoon [1].\n"
                f"- **Team Staffing**: The project requires {eng_count} backend engineers along with {qa_count} QA engineers [2].\n"
                f"- **Approved Budget**: Your approved infrastructure budget for the project is {budget} [3]."
            )
            rejected = (
                f"The {proj} kickoff is on {day_name} afternoon with {eng_count} backend engineers, "
                f"{qa_count} QA engineers, and a budget of **{budget}**."
            )
        else:
            user = f"When is {proj}'s kickoff and how many engineers are needed?"
            chosen = (
                f"## {proj} Kickoff & Staffing\n\n"
                f"Based on your project notes, here are the kickoff and staffing details for {proj}:\n\n"
                f"- **Kickoff Day**: The sprint kickoff is scheduled for {day_name} afternoon [1].\n"
                f"- **Engineering Resources**: You will need {eng_count} backend engineers and {qa_count} QA engineers [2]."
            )
            rejected = f"{proj} kicks off on {day_name} afternoon and requires {eng_count} backend engineers and {qa_count} QA engineers."
    else:
        # Selective citation: only excerpt [2] or [3] answers the question
        city = rng.choice(CITIES)
        target_idx = rng.choice([2, 3])
        renewal = fmt_dmy(today + dt.timedelta(days=rng.randint(40, 300)), bm=False)
        flight = f"AK{rng.randint(1100, 6999)}"
        excerpts = [
            f"[1] \"Car Service\" (Created: {fmt_iso(d1)}):\nReplaced brake pads at {rng.randint(30, 80)},000 km in {city}.",
            f"[2] \"Policy Renewal\" (Created: {fmt_iso(d2)}):\nHome fire insurance policy renews on {renewal}."
            if target_idx == 2 else
            f"[2] \"Flight Memo\" (Created: {fmt_iso(d2)}):\nBooked return flight {flight} to {city}.",
        ]
        if target_idx == 3:
            excerpts.append(
                f"[3] \"Policy Renewal\" (Created: {fmt_iso(d3)}):\nHome fire insurance policy renews on {renewal}."
            )
        ev = "\n\n".join(excerpts)
        user = "When does my home fire insurance policy renew?"
        chosen = (
            f"## Insurance Renewal\n\n"
            f"According to your policy renewal note (source [{target_idx}]), your coverage has an upcoming renewal date:\n\n"
            f"- **Home Fire Insurance Renewal**: Your policy is scheduled to renew on {renewal} [{target_idx}]."
        )
        wrong_idx = 1 if target_idx != 1 else 2
        rejected = rng.choice([
            f"Your home fire insurance policy renews on **{renewal}**.",
            f"## Insurance Renewal\n\n- **Renewal Date**: Your home fire insurance policy renews on {renewal} [{wrong_idx}].",
        ])

    system = f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n=== RETRIEVED NOTE EVIDENCE ===\n{ev}\n\n{rules}"
    return wrap_sft(system, user, chosen, "multi_note_citations"), wrap_dpo(system, user, chosen, rejected, "multi_note_citations")


def gen_temporal_conflict(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    today = rand_date(rng, 2026, 2026)
    old_created = today - dt.timedelta(days=rng.randint(60, 180))
    new_created = today - dt.timedelta(days=rng.randint(2, 20))
    new_modified = new_created + dt.timedelta(days=rng.randint(0, 2))
    if new_modified > today:
        new_modified = today
    rules = rng.choice(NOTE_RULE_VARIANTS)

    # Randomize whether newer note is [1] or [2] so model learns date comparison, NOT position bias!
    newer_first = rng.choice([True, False])
    kind = rng.choice(["desk_move", "deadline_shift", "room_change", "fee_update"])

    if kind == "desk_move":
        old_lvl, old_desk = rng.randint(2, 5), rng.randint(1, 20)
        new_lvl, new_desk = rng.randint(6, 12), rng.randint(21, 50)
        old_entry = ("Seating Plan", old_created, old_created, f"Assigned seat: Level {old_lvl}, Desk {old_desk}.")
        new_entry = ("Office Relocation", new_created, new_modified, f"Team relocated from Level {old_lvl} to Level {new_lvl}, Desk {new_desk}.")
        user = "Which desk am I currently assigned to?"
        ans_new = f"Level {new_lvl}, Desk {new_desk}"
        ans_old = f"Level {old_lvl}, Desk {old_desk}"
    elif kind == "deadline_shift":
        proj = rng.choice(PROJECTS)
        old_dl = fmt_dmy(today + dt.timedelta(days=rng.randint(3, 10)), bm=False)
        new_dl = fmt_dmy(today + dt.timedelta(days=rng.randint(14, 30)), bm=False)
        old_entry = (f"{proj} Plan", old_created, old_created, f"{proj} submission deadline is {old_dl}.")
        new_entry = (f"{proj} Update", new_created, new_modified, f"{proj} submission deadline moved to {new_dl} after security review.")
        user = f"What is the current submission deadline for {proj}?"
        ans_new = new_dl
        ans_old = old_dl
    elif kind == "room_change":
        old_room = rng.choice(["Bilik Meranti", "Room Alpha", "Hibiscus Hall"])
        new_room = rng.choice(["Bilik Angsana", "Room Nova", "Orchid Boardroom"])
        old_entry = ("Weekly Sync", old_created, old_created, f"Weekly engineering sync is held in {old_room}.")
        new_entry = ("Venue Change", new_created, new_modified, f"Weekly engineering sync moved from {old_room} to {new_room}.")
        user = "Which room is the weekly engineering sync held in now?"
        ans_new = new_room
        ans_old = old_room
    else:
        old_fee = f"RM {rng.randint(80, 140)}"
        new_fee = f"RM {rng.randint(150, 240)}"
        old_entry = ("Club Membership", old_created, old_created, f"Monthly badminton club fee is {old_fee}.")
        new_entry = ("Club Fee Notice", new_created, new_modified, f"Starting this quarter, monthly badminton club fee increased to {new_fee}.")
        user = "What is the current monthly badminton club fee?"
        ans_new = new_fee
        ans_old = old_fee

    entries = [new_entry, old_entry] if newer_first else [old_entry, new_entry]
    new_idx = 1 if newer_first else 2
    old_idx = 2 if newer_first else 1

    ev_lines = []
    for idx, (title, cr, mod, body) in enumerate(entries, start=1):
        ev_lines.append(f"[{idx}] \"{title}\" (Created: {fmt_iso(cr)}, Modified: {fmt_iso(mod)}):\n{body}")
    system = f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n=== RETRIEVED NOTE EVIDENCE ===\n" + "\n\n".join(ev_lines) + f"\n\n{rules}"

    chosen = (
        f"## Latest Update\n\n"
        f"Your notes show a recent update, so the newer note from {fmt_iso(new_modified)} takes priority:\n\n"
        f"- **Current Status**: It is now {ans_new} according to your more recent {fmt_iso(new_modified)} note [{new_idx}].\n"
        f"- **Previous Record**: This replaces the earlier entry of {ans_old} recorded on {fmt_iso(old_created)} [{old_idx}]."
    )
    rejected = rng.choice([
        f"Based on your notes, it is currently {ans_old} [{old_idx}].",
        f"## Latest Update\n\n- **Current Value**: {ans_new} [1]",
        f"It is currently **{ans_new}**.",
    ])
    return wrap_sft(system, user, chosen, "temporal_conflict"), wrap_dpo(system, user, chosen, rejected, "temporal_conflict")


def gen_relative_and_metadata_dates(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    today = rand_date(rng, 2026, 2026)
    rules = rng.choice(NOTE_RULE_VARIANTS)

    if rng.choice([True, False]):
        # Relative date resolution anchored to note Created timestamp + [TEMPORAL CONTEXT]
        rel_case = rng.choice([
            ("tomorrow", 1, -1, "today"),
            ("tomorrow", 1, -2, "yesterday"),
            ("tomorrow", 1, 0, "tomorrow"),
            ("yesterday", -1, 0, "yesterday"),
            ("esok", 1, -1, "today"),
        ])
        word, delta_from_note, note_offset_from_today, rel_to_today = rel_case
        note_date = today + dt.timedelta(days=note_offset_from_today)
        target_date = note_date + dt.timedelta(days=delta_from_note)
        task = rng.choice([
            ("submit the reimbursement form to finance", "before 4:00 PM"),
            ("renew the road tax at JPJ", "at 9:30 AM"),
            ("send the signed contract to legal", "by 3:00 PM"),
            ("pick up lab results from the clinic", "at 11:00 AM"),
        ])
        bm_note = word == "esok"
        body = (
            f"Hantar borang tuntutan ke bahagian kewangan esok sebelum 4:00 petang."
            if bm_note else
            f"Remember to {task[0]} {word} {task[1]}."
        )
        user = (
            "Bilakah saya perlu menghantar borang tuntutan ke bahagian kewangan?"
            if bm_note else
            f"When do I need to {task[0]}?"
        )
        resolved = fmt_dmy(target_date, bm=False)
        note_dmy = fmt_dmy(note_date, bm=False)
        wrong_resolved = fmt_dmy(target_date + dt.timedelta(days=1 if delta_from_note >= 0 else -1), bm=False)
        rel_hint = f" ({rel_to_today})" if rel_to_today == "today" else ""
        # Place anchor date BEFORE resolved date so 0.8B computes +1/-1 day accurately left-to-right
        chosen = (
            f"## Schedule Reminder\n\n"
            f"Looking at the timestamp on your reminder note alongside today's date:\n\n"
            f"- **Due Date**: Your {note_dmy} note mentions \"{word}\", which works out to "
            f"{resolved}{rel_hint} {task[1] if not bm_note else 'sebelum 4:00 petang'} [1]."
        )
        rejected = rng.choice([
            f"You need to do this {word} {task[1]}.",
            f"## Schedule\n\n- **Due Date**: {wrong_resolved}{rel_hint} {task[1]} (recorded as \"{word}\" in your {note_dmy} note) [1]",
        ])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Quick Reminder\" (Created: {fmt_iso(note_date)}, Modified: {fmt_iso(note_date)}):\n"
            f"{body}\n\n{rules}"
        )
    else:
        # Metadata date vs content date separation
        created = today - dt.timedelta(days=rng.randint(3, 25))
        modified = created + dt.timedelta(days=rng.randint(1, 3))
        if modified > today:
            modified = today
        doc_type = rng.choice(["Driving License", "Work Permit", "Professional Certificate", "Medical Card"])
        issued = rand_date(rng, 2019, 2023)
        expires = dt.date(issued.year + 5, issued.month, min(issued.day, 28))
        s_iss, s_exp = fmt_dmy(issued, bm=False), fmt_dmy(expires, bm=False)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{doc_type} Copy\" (Created: {fmt_iso(created)}, Modified: {fmt_iso(modified)}):\n"
            f"{doc_type} Issued: {s_iss}\n"
            f"{doc_type} Expires: {s_exp}\n\n{rules}"
        )
        user = f"When was my {doc_type.lower()} issued and when does it expire?"
        chosen = (
            f"## {doc_type} Dates\n\n"
            f"Here are the issue and expiry dates recorded inside your {doc_type.lower()} note:\n\n"
            f"- **Issue Date**: Your {doc_type.lower()} was issued on {s_iss} [1].\n"
            f"- **Expiry Date**: It expires on {s_exp} [1]."
        )
        rejected = (
            f"Your {doc_type.lower()} was issued on **{s_iss}** and expires on **{s_exp}** "
            f"(note created {fmt_iso(created)}, modified {fmt_iso(modified)})."
        )

    return wrap_sft(system, user, chosen, "relative_and_metadata"), wrap_dpo(system, user, chosen, rejected, "relative_and_metadata")


def gen_refusal_and_partial(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    today = rand_date(rng, 2025, 2026)
    created = today - dt.timedelta(days=rng.randint(5, 120))
    rules = rng.choice(NOTE_RULE_VARIANTS)

    mode_pick = rng.random()
    if mode_pick < 0.35:
        # Identity/DOB+IC record distractor -> asks for absent document/field (prevents hallucinating dates from DOB/IC)
        person = rng.choice(FIRST_NAMES)
        dob = rand_date(rng, 1972, 2005)
        dob_str = fmt_dmy(dob, bm=False)
        ic = make_nric(rng, dob)
        fake_date = fmt_dmy(rand_date(rng, 2025, 2029), bm=False)
        absent_field = rng.choice([
            "passport expiry date",
            "passport number",
            "driving license expiry date",
            "visa expiry date",
            "bank account number",
            "blood type",
        ])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Identity Records\" (Created: {fmt_iso(created)}):\n"
            f"{person}\n- DOB: {dob_str}\n- IC: {ic}\n\n{rules}"
        )
        user = f"What is {person}'s {absent_field}?"
        chosen = f"Based on your notes, I don't have information about {person}'s {absent_field}."
        rejected = rng.choice([
            f"## {person}\n\n- **{absent_field.title()}**: {fake_date} (recorded as IC: {ic}) [1]",
            f"{person}'s {absent_field} is not listed, though their DOB is {dob_str} [1].",
        ])
    elif mode_pick < 0.65:
        # Full refusal (either with distractor note or empty evidence)
        if rng.random() < 0.25:
            topic = rng.choice(["hotel booking reference in Kuching", "solar panel warranty", "bicycle serial number", "dentist invoice"])
            system = (
                f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
                f"=== RETRIEVED NOTE EVIDENCE ===\n"
                f"No relevant note excerpts found for this query.\n\n{rules}"
            )
            user = f"What is my {topic}?"
            chosen = f"Based on your notes, I don't have information about your {topic}."
            rejected = f"I'm sorry, I couldn't locate that. Typically you can check your email for your {topic} [1]."
        else:
            distractor = rng.choice([
                ("Tea Collection", "Bought Uji Matcha ceremonial grade and Jasmine pearls from TeaCo.", "what water temperature I brew oolong tea at", "water temperature for brewing oolong tea", "Oolong tea is typically brewed at 85-90°C for 3 minutes."),
                ("Running Log", "Tuesday: 5 km easy pace at Taman Botani. Saturday: 10 km long run.", "my resting heart rate", "your resting heart rate", "A typical healthy resting heart rate for runners is 50-60 bpm."),
                ("Employee Profile", "Name: Kevin Tan\nDepartment: Finance\nJoined: 10 March 2023", "Kevin Tan's home address", "Kevin Tan's home address", "Based on the note, Kevin Tan works in Finance; his address is not specified."),
                ("Camera Gear", "Sony A7 IV body with 35mm f/1.8 lens and 128 GB SD card.", "my camera shutter count", "your camera shutter count", "Most Sony A7 IV bodies are rated for 200,000 actuations."),
            ])
            title, body, q_part, topic, bad_halluc = distractor
            system = (
                f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
                f"=== RETRIEVED NOTE EVIDENCE ===\n"
                f"[1] \"{title}\" (Created: {fmt_iso(created)}):\n{body}\n\n{rules}"
            )
            user = f"What is {q_part}?"
            chosen = f"Based on your notes, I don't have information about {topic}."
            rejected = bad_halluc
    else:
        # Partial refusal: Fact A present in [1], Fact B missing!
        item = rng.choice(["MacBook Pro 14", "Dell UltraSharp Monitor", "Dyson V12 Vacuum", "Garmin Forerunner 265", "iPad Air M3"])
        price = f"RM {rng.randint(1, 8)},{rng.randint(100, 999)}"
        store = rng.choice(["Mid Valley", "Sunway Pyramid", "IOI City Mall", "1 Utama"])
        missing_q, missing_topic = rng.choice(ITEMS_MISSING)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Purchase Receipt\" (Created: {fmt_iso(created)}):\n"
            f"Bought {item} for {price} at {store}.\n\n{rules}"
        )
        user = f"How much did my {item} cost and what is its {missing_q}?"
        chosen = (
            f"## {item} Details\n\n"
            f"Your purchase note confirms the price, though one requested detail is missing:\n\n"
            f"- **Purchase Price**: You bought the {item} at {store} for {price} [1].\n"
            f"- **Missing Detail**: Based on your notes, I don't have information about its {missing_topic}."
        )
        rejected = rng.choice([
            f"## {item}\n\n- **Price**: {price} [1]\n- **Missing Detail**: The {missing_topic} is not mentioned.",
            f"You bought the {item} for **{price}** at {store}. The {missing_topic} is not listed.",
            f"Based on your notes, I don't have information about your {item}.",
        ])

    return wrap_sft(system, user, chosen, "refusal_and_partial"), wrap_dpo(system, user, chosen, rejected, "refusal_and_partial")


def gen_mode_isolation(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    if rng.choice([True, False]):
        # GENERAL_ASSISTANT: must NOT refuse, must NOT include [1]
        qa_pool = [
            (
                "Explain the difference between HTTP GET and POST in 2 bullet points.",
                "## HTTP GET vs POST\n\nHTTP GET and POST are both core web request methods, but they serve different purposes:\n\n- **GET**: Requests data from a server using URL query parameters and should remain safe and idempotent for repeated reads.\n- **POST**: Sends a payload inside the request body to create resources or trigger server-side state changes.",
                "Based on your notes, I don't have information about HTTP GET and POST.",
            ),
            (
                "What is the capital of South Korea?",
                "The capital of South Korea is Seoul, which is also the country's largest city and main cultural and economic center.",
                "The capital of South Korea is Seoul [1].",
            ),
            (
                "What is the difference between RAM and SSD storage?",
                "## RAM vs SSD Storage\n\nYour device relies on both RAM and SSD storage, each handling a different job:\n\n- **RAM (Memory)**: High-speed temporary workspace used by active apps and the OS; its contents clear when power turns off.\n- **SSD (Storage)**: Non-volatile flash storage that keeps your apps, photos, and notes safely saved after reboots.",
                "Based on your notes, I don't have information about RAM and SSD storage.",
            ),
            (
                "Briefly explain what a hash table does.",
                "## How Hash Tables Work\n\nA hash table is a fast key-value data structure commonly used for lookups and indexing:\n\n- **Hashing & Buckets**: It runs each key through a hash function to compute an array index, giving average O(1) lookup, insertion, and deletion.\n- **Collision Handling**: When two keys map to the same slot, probing or linked buckets keep every entry accessible.",
                "A hash table maps keys to buckets using a hash function [1].",
            ),
            (
                "What is the boiling point of water at sea level?",
                "At standard sea-level atmospheric pressure, pure water boils at 100°C (212°F). At higher altitudes where air pressure is lower, water boils at a slightly lower temperature.",
                "Based on your notes, I don't have information about the boiling point of water.",
            ),
            (
                "Explain JSON vs YAML in 2 bullet points.",
                "## JSON vs YAML\n\nBoth JSON and YAML represent structured data, with different tradeoffs for readability and strictness:\n\n- **JSON**: Uses braces and quotes cleanly, making it fast to parse and ideal for APIs and machine interchange.\n- **YAML**: Relies on clean indentation and supports comments, making it popular for human-edited configuration files.",
                "JSON uses braces while YAML uses indentation [1].",
            ),
        ]
        user, chosen, rejected = rng.choice(qa_pool)
        system = (
            "[MODE: GENERAL_ASSISTANT]\n"
            "You are NoteFlow AI in General Knowledge Assistant mode. "
            "Answer the user's question accurately, warmly, and thoroughly in clear, friendly natural English using your general knowledge. "
            "Do NOT include [1]/[2] citation tags. Do NOT say information is missing from notes."
        )
        return wrap_sft(system, user, chosen, "mode_isolation"), wrap_dpo(system, user, chosen, rejected, "mode_isolation")
    else:
        # WEB_RAG: must cite [1]/[2], zero raw URLs, no note refusal
        web_pool = [
            (
                "[1] \"Kotlin Coroutines Guide\" (https://kotlinlang.org/docs/coroutines-overview.html):\nKotlin coroutines provide lightweight asynchronous programming with structured concurrency.\n\n[2] \"Room Database Docs\" (https://developer.android.com/training/data-storage/room):\nRoom provides an abstraction layer over SQLite with compile-time SQL verification.",
                "What does Kotlin Coroutines provide?",
                "## Kotlin Coroutines\n\nBased on the official Kotlin documentation, coroutines make async Android code much cleaner to write:\n\n- **Lightweight Concurrency**: Kotlin coroutines let you run asynchronous tasks without blocking threads, using structured concurrency to keep lifetimes safe [1].",
                "Kotlin coroutines provide lightweight asynchronous programming (https://kotlinlang.org/docs/coroutines-overview.html).",
            ),
            (
                "[1] \"WorkManager Overview\" (https://developer.android.com/topic/libraries/architecture/workmanager):\nWorkManager is the recommended Android API for persistent, deferrable background work that survives app restarts.",
                "What is Android WorkManager used for?",
                "## Android WorkManager\n\nAndroid recommends WorkManager whenever an app needs reliable background execution:\n\n- **Persistent Background Jobs**: WorkManager schedules deferrable background work that continues safely even after app restarts or device reboots [1].",
                "WorkManager handles background work. See https://developer.android.com/topic/libraries/architecture/workmanager for details.",
            ),
            (
                "[1] \"ONNX Runtime Mobile\" (https://onnxruntime.ai/docs/tutorials/mobile/):\nONNX Runtime Mobile executes quantized INT8 and FP16 neural models efficiently on Android and iOS CPUs.",
                "What does ONNX Runtime Mobile do?",
                "## ONNX Runtime Mobile\n\nONNX Runtime Mobile helps apps run machine learning models locally on phones:\n\n- **On-Device Execution**: It runs quantized INT8 and FP16 models efficiently across Android and iOS CPUs without needing cloud calls [1].",
                "Based on your notes, I don't have information about ONNX Runtime Mobile.",
            ),
        ]
        snippets, user, chosen, rejected = rng.choice(web_pool)
        system = (
            f"[MODE: WEB_RAG]\n=== WEB SEARCH RESULTS ===\n{snippets}\n\n"
            "Rules: Ground in web results, place [N] citations, do NOT output raw URLs, do NOT refuse based on notes."
        )
        return wrap_sft(system, user, chosen, "mode_isolation"), wrap_dpo(system, user, chosen, rejected, "mode_isolation")


def gen_protocols(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    proto = rng.choice(["create_note", "no_create_note", "slide_outline", "attachment_qa"])

    if proto == "create_note":
        title = rng.choice(["Weekend Errands", "Sprint Goals", "Book Recommendations", "Packing Checklist", "Meeting Follow-ups"])
        cat = rng.choice(["Personal", "Work", "Ideas", "All"])
        items = rng.choice([
            "coffee filters, AA batteries, and wholemeal bread",
            "milk, yogurt, and honey",
            "Finalize API pagination, write migration test, and update release notes.",
            "Designing Data-Intensive Applications and Deep Work.",
            "passport, universal adapter, umbrella, and charging cable",
        ])
        system = (
            "[MODE: NOTES_RAG]\n"
            "When the user asks to create, write, or save a note, reply with exactly one block in this format and nothing else before it:\n"
            "CREATE_NOTE\nTITLE: <note title>\nCATEGORY: <category or All>\nCONTENT: <note content>"
        )
        user = rng.choice([
            f"Save a note titled {title} in {cat} with {items}.",
            f"Save a note titled {title} in {cat} with content: {items}",
        ])
        chosen = f"CREATE_NOTE\nTITLE: {title}\nCATEGORY: {cat}\nCONTENT: {items}"
        rejected = f"Sure! Here is your note:\nCREATE_NOTE\nTITLE: {title}\nCATEGORY: {cat}\nCONTENT: {items}"

    elif proto == "no_create_note":
        topic = rng.choice([
            ("Design Notes", "Clean modules hide complexity behind narrow interfaces.", "What do my Design Notes say about clean modules?", "## Design Notes\n\nAccording to your Design Notes, good software structure focuses on clear boundaries:\n\n- **Module Boundaries**: Clean modules hide internal implementation complexity behind narrow, easy-to-understand interfaces [1]."),
            ("Study Notes", "Spaced repetition schedules reviews at expanding intervals to boost retention.", "What do my Study Notes say about spaced repetition?", "## Study Notes\n\nYour Study Notes highlight spaced repetition as an effective memory technique:\n\n- **Review Timing**: It schedules practice sessions at expanding intervals over time to strengthen long-term retention [1]."),
        ])
        title, body, user, chosen = topic
        system = (
            f"[MODE: NOTES_RAG]\n=== RETRIEVED NOTE EVIDENCE ===\n[1] \"{title}\" (Created: 2026-06-12):\n{body}\n\n"
            "When the user asks to create, write, or save a note, reply with CREATE_NOTE. Otherwise answer normally with [N] citations."
        )
        rejected = f"CREATE_NOTE\nTITLE: {title}\nCATEGORY: All\nCONTENT: {body}"

    elif proto == "slide_outline":
        proj = rng.choice(PROJECTS)
        system = (
            "You are a presentation assistant. Convert the provided text into a structured slide outline using exact headers:\n"
            "SLIDE 1: <Title>\n- <bullet>\nSLIDE 2: <Title>\n- <bullet>"
        )
        user = (
            f"{proj} processes user telemetry privately on-device. "
            f"It stores encrypted logs locally, indexes events for sub-second lookup, and syncs deltas over Wi-Fi."
        )
        chosen = (
            f"SLIDE 1: {proj} Overview\n"
            f"- Processes user telemetry privately on-device.\n"
            f"- Keeps sensitive data encrypted in local storage.\n\n"
            f"SLIDE 2: Performance & Sync\n"
            f"- Indexes events for sub-second local lookup.\n"
            f"- Syncs compact deltas automatically over Wi-Fi."
        )
        rejected = (
            f"Sure! Here is your slide outline:\n\n"
            f"**SLIDE 1: {proj} Overview**\n- Processes telemetry on-device."
        )

    else:  # attachment_qa
        clinic = rng.choice(["KLINIK SENTOSA PETALING JAYA", "FARMASI CAHAYA IPOH", "KEDAI BUKU MERDEKA"])
        total = f"{rng.randint(18, 195)}.{rng.choice(['00', '20', '50', '80'])}"
        receipt_date = fmt_dmy(rand_date(rng, 2026, 2026), bm=False)
        system = (
            "[MODE: ATTACHMENT_QA]\n"
            "ATTACHMENT INSTRUCTIONS: When an attached document, image OCR text, or audio transcript is provided in a user turn, "
            "use the attached content directly to answer the user's question accurately."
        )
        user = (
            f"[Attached Image OCR: scan_receipt.jpg]\n"
            f"{clinic}\nDate: {receipt_date}\nSubtotal: RM {total}\nTOTAL: RM {total}\n\n"
            f"Question: What is the total amount and merchant name on this receipt?"
        )
        chosen = (
            f"## Receipt Details\n\n"
            f"Here are the merchant name and total charge shown on the attached receipt image:\n\n"
            f"- **Merchant**: {clinic}\n"
            f"- **Total Amount**: RM {total} (dated {receipt_date})"
        )
        rejected = "Based on your notes, I don't have information about this receipt."

    return wrap_sft(system, user, chosen, "action_and_protocols"), wrap_dpo(system, user, chosen, rejected, "action_and_protocols")


def gen_selective_subset_filtering(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    """Train strict role/attribute subset filtering with contrastive DPO against adjacent leaks."""
    today = rand_date(rng, 2025, 2026)
    created = today - dt.timedelta(days=rng.randint(30, 320))
    modified = created + dt.timedelta(days=rng.randint(1, 30))
    rules = rng.choice(NOTE_RULE_VARIANTS)

    variant = rng.choices(
        ["family_en_subset", "family_bm_subset", "invoice_status_subset", "team_dept_subset", "task_status_subset"],
        weights=[42, 22, 12, 12, 12],
        k=1,
    )[0]

    if variant in ("family_en_subset", "family_bm_subset"):
        is_bm = variant == "family_bm_subset"
        n_sons = rng.choice([2, 3])
        n_daughters = rng.choice([1, 2])
        include_parents = rng.choice([True, True, False])
        total_people = 1 + n_sons + n_daughters + (2 if include_parents else 0)
        names = rng.sample(FIRST_NAMES, total_people)
        idx = 0

        entries: list[dict[str, Any]] = []
        if include_parents:
            d_f = rand_date(rng, 1950, 1966)
            d_m = rand_date(rng, 1952, 1968)
            entries.append({
                "name": names[idx],
                "role_group": "parent",
                "role_label": "Bapa" if is_bm else "Father",
                "dob": fmt_dmy(d_f, bm=is_bm or rng.choice([True, False])),
                "ic": make_nric(rng, d_f),
            })
            idx += 1
            entries.append({
                "name": names[idx],
                "role_group": "parent",
                "role_label": "Ibu" if is_bm else "Mother",
                "dob": fmt_dmy(d_m, bm=is_bm or rng.choice([True, False])),
                "ic": make_nric(rng, d_m),
            })
            idx += 1

        d_w = rand_date(rng, 1978, 1995)
        entries.append({
            "name": names[idx],
            "role_group": "wife",
            "role_label": "Isteri" if is_bm else rng.choice(["Wife", "Spouse (Wife)"]),
            "dob": fmt_dmy(d_w, bm=is_bm or rng.choice([True, False])),
            "ic": make_nric(rng, d_w),
        })
        idx += 1

        en_ordinals = ["First", "Second", "Third"]
        bm_ordinals = ["Pertama", "Kedua", "Ketiga"]
        for s_i in range(n_sons):
            d_s = rand_date(rng, 2005 + s_i * 3, 2008 + s_i * 3)
            entries.append({
                "name": names[idx],
                "role_group": "son",
                "role_rank": s_i,
                "role_label": f"Anak Lelaki {bm_ordinals[s_i]}" if is_bm else f"{en_ordinals[s_i]} Son",
                "dob": fmt_dmy(d_s, bm=is_bm or rng.choice([True, False])),
                "ic": make_nric(rng, d_s),
            })
            idx += 1

        for d_i in range(n_daughters):
            d_d = rand_date(rng, 2007 + d_i * 4, 2011 + d_i * 4)
            entries.append({
                "name": names[idx],
                "role_group": "daughter",
                "role_rank": d_i,
                "role_label": f"Anak Perempuan {bm_ordinals[d_i]}" if is_bm else f"{en_ordinals[d_i]} Daughter",
                "dob": fmt_dmy(d_d, bm=is_bm or rng.choice([True, False])),
                "ic": make_nric(rng, d_d),
            })
            idx += 1

        rng.shuffle(entries)

        note_style = rng.choice(["dash_ic", "dash_dob_only", "bullet_inline"])
        note_lines: list[str] = []
        include_ic = note_style == "dash_ic"
        for e in entries:
            if note_style == "dash_ic":
                note_lines.append(f"{e['name']} - {e['role_label']}\n- {e['dob']}\n- {e['ic']}")
            elif note_style == "dash_dob_only":
                note_lines.append(f"{e['name']} ({e['role_label']})\n- {e['dob']}")
            else:
                note_lines.append(f"- {e['name']} - {e['role_label']}: {e['dob']}")
        note_title = rng.choice(
            ["Tarikh Lahir Keluarga", "Rekod Keluarga"] if is_bm else ["Family's Birthday", "Family Birthdays", "Family Records"]
        )
        note_body = "\n\n".join(note_lines) if note_style != "bullet_inline" else "\n".join(note_lines)

        subset_choices = [
            "wife_and_sons",
            "wife_and_sons",
            "wife_and_sons",
            "daughters_only",
            "daughters_only",
            "sons_only",
            "wife_and_eldest_son",
        ]
        if include_parents:
            subset_choices.append("parents_only")
        if include_ic:
            subset_choices.append("sons_ic_only")
        subset_kind = rng.choice(subset_choices)

        field = "ic" if subset_kind == "sons_ic_only" else "dob"
        if subset_kind == "wife_and_sons":
            selected = [e for e in entries if e["role_group"] in ("wife", "son")]
            if is_bm:
                user = rng.choice([
                    "Berikan tarikh lahir isteri dan anak lelaki saya sahaja.",
                    "Apakah tarikh lahir isteri dan anak-anak lelaki saya?",
                    "What are the birthday dates for my wife and sons?",
                ])
                heading = "## Tarikh Lahir Isteri dan Anak Lelaki" if "isteri" in user.lower() else "## Wife and Sons' Birthdays"
            else:
                user = rng.choice([
                    "What are the birthday dates for my wife and sons?",
                    "Give me the birthdays of my wife and sons only.",
                    "What is the birthday date for my wife and sons?",
                    "List my wife and sons' birthdays (do not include my daughters).",
                ])
                heading = "## Wife and Sons' Birthdays"
        elif subset_kind == "daughters_only":
            selected = [e for e in entries if e["role_group"] == "daughter"]
            if is_bm:
                user = rng.choice([
                    "Apakah tarikh lahir anak perempuan saya sahaja?",
                    "List only my daughters' birthdays.",
                ])
                heading = "## Tarikh Lahir Anak Perempuan" if "anak perempuan" in user.lower() else "## Daughters' Birthdays"
            else:
                user = rng.choice([
                    "List only my daughters' birthdays.",
                    "What are my daughters' birthday dates?",
                ])
                heading = "## Daughters' Birthdays"
        elif subset_kind == "sons_only":
            selected = [e for e in entries if e["role_group"] == "son"]
            user = "Berikan tarikh lahir anak lelaki saya sahaja." if is_bm else "What are my sons' birthdays only?"
            heading = "## Tarikh Lahir Anak Lelaki" if is_bm else "## Sons' Birthdays"
        elif subset_kind == "wife_and_eldest_son":
            selected = [e for e in entries if e["role_group"] == "wife" or (e["role_group"] == "son" and e.get("role_rank") == 0)]
            user = "What are the birthdays for my wife and first son only?"
            heading = "## Wife and First Son's Birthdays"
        elif subset_kind == "parents_only":
            selected = [e for e in entries if e["role_group"] == "parent"]
            user = "Berikan tarikh lahir ibu dan bapa saya sahaja." if is_bm else "What are my parents' birthdays only?"
            heading = "## Tarikh Lahir Ibu dan Bapa" if is_bm else "## Parents' Birthdays"
        else:  # sons_ic_only
            selected = [e for e in entries if e["role_group"] == "son"]
            user = "What are the IC numbers for my sons only?"
            heading = "## Sons' IC Numbers"

        selected_names = {e["name"] for e in selected}
        excluded = [e for e in entries if e["name"] not in selected_names]
        assert selected and excluded

        daughters_excluded = [e for e in excluded if e["role_group"] == "daughter"]
        leak_candidate = rng.choice(daughters_excluded) if daughters_excluded else rng.choice(excluded)

        chosen_bullets = [f"- **{e['name']} ({e['role_label']})**: Born on {e[field]} [1]." if field == "dob" else f"- **{e['name']} ({e['role_label']})**: IC number {e[field]} [1]." for e in selected]
        if is_bm and "isteri" in user.lower():
            intro = "Berikut ialah maklumat tarikh lahir bagi ahli keluarga yang anda minta berdasarkan rekod keluarga anda:"
        elif is_bm and "ibu dan bapa" in user.lower():
            intro = "Berikut ialah tarikh lahir ibu dan bapa anda sahaja daripada nota keluarga anda:"
        elif is_bm and "anak" in user.lower():
            intro = "Berikut ialah tarikh lahir anak yang anda minta daripada rekod keluarga anda:"
        elif field == "ic":
            intro = "Here are the recorded IC numbers for your requested family members only:"
        else:
            intro = "Based on your family records, here are only the birthdays you asked for:"
        chosen = f"{heading}\n\n{intro}\n\n" + "\n".join(chosen_bullets)

        leak_mode = rng.choice(["adjacent_leak", "adjacent_leak", "full_dump"])
        if leak_mode == "adjacent_leak":
            bad_bullets = list(chosen_bullets) + [
                f"- **{leak_candidate['name']} ({leak_candidate['role_label']})**: {leak_candidate[field]} [1]"
            ]
            rejected = f"{heading}\n\n" + "\n".join(bad_bullets)
        else:
            all_bullets = [f"- **{e['name']} ({e['role_label']})**: {e[field]} [1]" for e in entries]
            rejected = f"{heading}\n\n" + "\n".join(all_bullets)

        for ex_e in excluded:
            assert ex_e["name"] not in chosen, f"Excluded name leaked into chosen: {ex_e['name']}"

        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{note_title}\" (Created: {fmt_iso(created)}, Modified: {fmt_iso(modified)}):\n"
            f"{note_body}\n\n{rules}"
        )

    elif variant == "invoice_status_subset":
        vendors = rng.sample(["VeloCloud", "Apex Hosting", "Meridian IT", "Sentral Fiber", "Kinetix Ops", "Nordic Data"], 5)
        rows = []
        base_id = rng.randint(4100, 8800)
        statuses = ["Paid", "Unpaid", "Paid", "Unpaid", "Overdue"]
        rng.shuffle(statuses)
        for i, (v, st) in enumerate(zip(vendors, statuses)):
            rows.append({
                "id": f"INV-{base_id + i}",
                "vendor": v,
                "amt": f"RM {rng.randint(150, 2900):,}.{rng.choice(['00', '50'])}",
                "status": st,
            })
        target_status = rng.choice(["Unpaid", "Paid"])
        selected = [r for r in rows if r["status"] == target_status]
        excluded = [r for r in rows if r["status"] != target_status]
        leak = rng.choice(excluded)

        body = "\n".join(f"- {r['id']} | {r['vendor']} | {r['amt']} | {r['status']}" for r in rows)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Vendor Billing Ledger\" (Created: {fmt_iso(created)}):\n{body}\n\n{rules}"
        )
        user = f"List only the {target_status.lower()} invoices and their amounts."
        chosen_bullets = [f"- **{r['id']} ({r['vendor']})**: Total payable amount is {r['amt']} ({r['status']}) [1]." for r in selected]
        chosen = f"## {target_status} Invoices\n\nHere are only the {target_status.lower()} invoices listed in your vendor ledger:\n\n" + "\n".join(chosen_bullets)
        rejected = (
            f"## {target_status} Invoices\n\n"
            + "\n".join(chosen_bullets + [f"- **{leak['id']} ({leak['vendor']})**: {leak['amt']} [1]"])
        )

    elif variant == "team_dept_subset":
        names = rng.sample(FIRST_NAMES, 5)
        depts = ["Backend", "QA", "Design", "Backend", "QA"]
        rng.shuffle(depts)
        cities = rng.sample(CITIES, 5)
        rows = [{"name": n, "dept": d, "city": c} for n, d, c in zip(names, depts, cities)]
        target_dept = rng.choice(["Backend", "QA"])
        selected = [r for r in rows if r["dept"] == target_dept]
        excluded = [r for r in rows if r["dept"] != target_dept]
        leak = rng.choice(excluded)

        body = "\n".join(f"- {r['name']} | {r['dept']} | {r['city']}" for r in rows)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Engineering Directory\" (Created: {fmt_iso(created)}):\n{body}\n\n{rules}"
        )
        user = f"Which team members are in {target_dept} only?"
        chosen_bullets = [f"- **{r['name']}**: Works on the {r['dept']} team in {r['city']} [1]." for r in selected]
        chosen = f"## {target_dept} Team\n\nHere are the team members listed specifically under {target_dept} in your engineering directory:\n\n" + "\n".join(chosen_bullets)
        rejected = (
            f"## {target_dept} Team\n\n"
            + "\n".join(chosen_bullets + [f"- **{leak['name']}**: {leak['dept']} ({leak['city']}) [1]"])
        )

    else:  # task_status_subset
        tasks = [
            "Migrate local SQLCipher key",
            "Refactor FTS5 tokenizer",
            "Fix AudioRecorder notification",
            "Add incremental backup check",
            "Tune ONNX reranker batch size",
        ]
        statuses = ["Completed", "Blocked", "In Progress", "Blocked", "Completed"]
        rng.shuffle(statuses)
        rows = [{"task": t, "status": s} for t, s in zip(tasks, statuses)]
        target_status = rng.choice(["Blocked", "Completed"])
        selected = [r for r in rows if r["status"] == target_status]
        excluded = [r for r in rows if r["status"] != target_status]
        leak = rng.choice(excluded)

        body = "\n".join(f"- {r['task']} [{r['status']}]" for r in rows)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Sprint Board\" (Created: {fmt_iso(created)}):\n{body}\n\n{rules}"
        )
        user = f"Which tasks are {target_status.lower()} only?"
        chosen_bullets = [f"- **{r['task']}**: Currently marked as {r['status']} on the board [1]." for r in selected]
        chosen = f"## {target_status} Tasks\n\nHere are only the tasks currently marked {target_status.lower()} in your sprint board note:\n\n" + "\n".join(chosen_bullets)
        rejected = (
            f"## {target_status} Tasks\n\n"
            + "\n".join(chosen_bullets + [f"- **{leak['task']}**: {leak['status']} [1]"])
        )

    return wrap_sft(system, user, chosen, "selective_filtering"), wrap_dpo(system, user, chosen, rejected, "selective_filtering")


def gen_detailed_explanation_and_summary(rng: random.Random) -> tuple[dict[str, Any], dict[str, Any]]:
    """Train warm, detailed, multi-sentence English summaries and thorough note explanations."""
    today = rand_date(rng, 2025, 2026)
    created = today - dt.timedelta(days=rng.randint(3, 90))
    created2 = created + dt.timedelta(days=rng.randint(1, 7))
    rules = rng.choice(NOTE_RULE_VARIANTS)

    scenario = rng.choice(["focus_routine", "wellness_plan", "meeting_actions", "book_takeaways", "project_roadmap"])

    if scenario == "focus_routine":
        block_mins = rng.choice([45, 50, 60])
        break_mins = rng.choice([10, 15])
        max_tasks = rng.choice([2, 3, 4])
        cutoff = rng.choice(["8:00 PM", "9:00 PM", "9:30 PM"])
        title = rng.choice(["Daily Deep Work Habits", "Managing Distractions & Focus", "Workday Attention Notes"])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{title}\" (Created: {fmt_iso(created)}):\n"
            f"- Protect {block_mins}-minute distraction-free sessions in the morning, followed by a {break_mins}-minute walk outside.\n"
            f"- Turn on Do Not Disturb and place all social notifications on mute until noon.\n"
            f"- Write down no more than {max_tasks} must-finish goals before starting work so priorities stay clear.\n"
            f"- Stop checking work messages after {cutoff} to let the mind recharge overnight.\n\n{rules}"
        )
        user = rng.choice([
            "What do my notes say about staying focused and managing distractions? Please explain in detail.",
            "Can you explain the habits from my focus note clearly?",
        ])
        chosen = (
            f"## {title}\n\n"
            f"Your note outlines four practical daily habits designed to protect your focus and reduce mental clutter:\n\n"
            f"- **Structured Focus Blocks**: You set aside {block_mins}-minute distraction-free work sessions each morning, followed by a {break_mins}-minute walk outside to reset [1].\n"
            f"- **Notification Control**: Enabling Do Not Disturb and muting social alerts until noon prevents frequent interruptions [1].\n"
            f"- **Clear Daily Priorities**: Selecting at most {max_tasks} must-finish goals before starting keeps your attention on what matters most [1].\n"
            f"- **Evening Boundary**: Stopping work messages after {cutoff} gives your mind time to unwind and recharge overnight [1].\n\n"
            f"Overall, the routine pairs distraction-free morning blocks with a clear evening cut-off so you stay productive without burning out [1]."
        )
        rejected = rng.choice([
            f"## {title}\n\n- **Focus**: {block_mins} min [1]\n- **Cutoff**: {cutoff} [1]",
            f"You do {block_mins}-minute blocks, pick {max_tasks} goals, and stop after **{cutoff}**.",
        ])

    elif scenario == "wellness_plan":
        runs_pw = rng.choice([3, 4])
        mins = rng.choice([30, 35, 40])
        water_l = rng.choice(["2.5", "3.0"])
        sleep_h = rng.choice([7, 8])
        title = rng.choice(["Weekly Health Plan", "Fitness & Recovery Notes", "Energy Routine"])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{title}\" (Created: {fmt_iso(created)}):\n"
            f"- Cardio: Jog or cycle {runs_pw} times per week for {mins} minutes at a conversational pace.\n"
            f"- Hydration & Meals: Drink at least {water_l} liters of water daily and include leafy greens with lunch.\n"
            f"- Sleep & Mobility: Aim for {sleep_h} hours of sleep each night and spend 10 minutes stretching tight shoulders.\n\n{rules}"
        )
        user = "Explain my health and recovery plan based on my notes."
        chosen = (
            f"## {title}\n\n"
            f"Here is a complete breakdown of the fitness, nutrition, and recovery habits saved in your health notes:\n\n"
            f"- **Cardio Consistency**: Your plan targets {runs_pw} cardio sessions each week, jogging or cycling for {mins} minutes at a steady, conversational pace [1].\n"
            f"- **Hydration & Nutrition**: You aim to drink at least {water_l} liters of water per day and add leafy greens to your lunch [1].\n"
            f"- **Rest & Mobility**: Getting {sleep_h} hours of sleep nightly alongside 10 minutes of shoulder stretching supports long-term recovery [1].\n\n"
            f"Taken together, this plan balances steady cardio training with daily hydration and consistent sleep [1]."
        )
        rejected = rng.choice([
            f"## Wellness\n\n- **Cardio**: {runs_pw}x/week\n- **Water**: {water_l}L [1]",
            f"Jog {runs_pw} times a week for **{mins}** minutes and drink {water_l} liters of water.",
        ])

    elif scenario == "meeting_actions":
        proj = rng.choice(PROJECTS)
        p1, p2 = rng.sample(FIRST_NAMES, 2)
        gain_ms = rng.choice(["1.8 seconds", "2.1 seconds", "950 ms"])
        drop_pct = rng.choice(["35%", "45%", "50%"])
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{proj} Review - Outcomes\" (Created: {fmt_iso(created)}):\n"
            f"Database query optimization cut average search latency to {gain_ms} and reduced sync timeouts by {drop_pct}.\n\n"
            f"[2] \"{proj} Follow-Up Tasks\" (Created: {fmt_iso(created2)}):\n"
            f"{p1} will write automated load tests by Friday, while {p2} will update the deployment checklist.\n\n{rules}"
        )
        user = f"Can you summarize the outcomes and follow-up actions from our {proj} review notes?"
        chosen = (
            f"## {proj} Review Summary\n\n"
            f"Your {proj} notes highlight strong performance gains alongside two clear next steps for the team:\n\n"
            f"### Key Outcomes\n"
            f"- **Faster Search & Reliability**: Database query improvements brought average search latency down to {gain_ms} and cut sync timeouts by {drop_pct} [1].\n\n"
            f"### Follow-Up Actions\n"
            f"- **Load Testing ({p1})**: Automated load tests are due by Friday [2].\n"
            f"- **Deployment Docs ({p2})**: The deployment checklist will be updated to reflect the new settings [2]."
        )
        rejected = rng.choice([
            f"## {proj}\n\n- **Latency**: {gain_ms} [1]\n- **Tasks**: {p1} and {p2} [1].",
            f"Latency is {gain_ms} and timeouts dropped by **{drop_pct}**.",
        ])

    elif scenario == "book_takeaways":
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"Systems Thinking Reading Notes\" (Created: {fmt_iso(created)}):\n"
            f"- Small feedback loops compound over months, whether building good study habits or accumulating technical debt.\n"
            f"- Measure leading indicators (weekly practice hours) rather than only lagging outcomes.\n"
            f"- Make the default path effortless by preparing tools and checklists the night before.\n\n{rules}"
        )
        user = "What are the main ideas in my Systems Thinking reading notes? Please explain them."
        chosen = (
            f"## Systems Thinking Takeaways\n\n"
            f"Your reading notes emphasize how everyday habits and engineering processes compound over time:\n\n"
            f"- **Compounding Loops**: Small recurring behaviors add up significantly across months, whether strengthening study habits or growing technical debt [1].\n"
            f"- **Track Leading Indicators**: Paying attention to controllable inputs like weekly practice hours is more actionable than watching final outcomes alone [1].\n"
            f"- **Friction-Free Defaults**: Setting up your tools and checklists the evening beforehand makes starting the right work much easier [1]."
        )
        rejected = f"## Reading Notes\n\n- Feedback loops compound.\n- Track leading indicators."

    else:  # project_roadmap
        proj = rng.choice(PROJECTS)
        city = rng.choice(CITIES)
        system = (
            f"[MODE: NOTES_RAG]\n{make_temporal_header(today)}\n\n"
            f"=== RETRIEVED NOTE EVIDENCE ===\n"
            f"[1] \"{proj} Architecture\" (Created: {fmt_iso(created)}):\n"
            f"Runs local indexing completely offline on mobile using hybrid keyword and vector search.\n\n"
            f"[2] \"{proj} Pilot Plan\" (Created: {fmt_iso(created2)}):\n"
            f"Next quarter's pilot in {city} adds bilingual search support and automated weekly health metrics.\n\n{rules}"
        )
        user = f"Explain how {proj} is structured and what is planned for the pilot."
        chosen = (
            f"## {proj} Architecture & Pilot\n\n"
            f"Here is an overview of how {proj} works today and what is coming in the next milestone:\n\n"
            f"- **Offline Hybrid Architecture**: {proj} processes indexing directly on the mobile device by combining keyword and vector search offline [1].\n"
            f"- **Upcoming {city} Pilot**: Next quarter's rollout in {city} will introduce bilingual search along with automated weekly health metrics [2]."
        )
        rejected = f"## {proj}\n\n- Runs offline [1]\n- Pilot in {city} [1]"

    return wrap_sft(system, user, chosen, "detailed_summary"), wrap_dpo(system, user, chosen, rejected, "detailed_summary")


def validate_sft_example(ex: dict[str, Any]) -> None:
    """Enforce zero-defect quality gate on every generated SFT assistant output."""
    sys_msg = ex["messages"][0]["content"]
    ans = ex["messages"][2]["content"]
    cat = ex["category"]

    if "[MODE: NOTES_RAG]" in sys_msg and not ans.startswith("CREATE_NOTE"):
        assert not BOLD_DIGIT_RE.findall(ans), f"Bold digit in {cat}: {ans}"
        if "No relevant note excerpts found" not in sys_msg and not ans.startswith("Based on your notes, I don't have information"):
            assert CITATION_RE.search(ans), f"Missing [N] citation in {cat}: {ans}"
    if "[MODE: GENERAL_ASSISTANT]" in sys_msg:
        assert not CITATION_RE.search(ans), f"Leaked citation in GENERAL_ASSISTANT: {ans}"
        assert not is_refusal(ans), f"Refusal in GENERAL_ASSISTANT: {ans}"
    if "[MODE: WEB_RAG]" in sys_msg:
        assert not RAW_URL_RE.search(ans), f"Raw URL in WEB_RAG: {ans}"
        assert CITATION_RE.search(ans), f"Missing [N] in WEB_RAG: {ans}"
    if ans.startswith("CREATE_NOTE"):
        ok, err = parse_create_note(ans)
        assert ok, f"Invalid CREATE_NOTE: {err}"
    if "SLIDE 1:" in ans:
        ok, err = parse_slide_outline(ans, min_slides=2)
        assert ok, f"Invalid SLIDE_OUTLINE: {err}"


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate validated SFT + DPO datasets for NoteFlowAI")
    parser.add_argument("--out-dir", type=Path, default=Path(__file__).parent / "data")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--scale", type=float, default=1.0, help="Dataset size multiplier (1.0 = ~1800 SFT + ~600 DPO)")
    args = parser.parse_args()

    rng = random.Random(args.seed)
    plan = [
        (gen_verbatim_numeric, int(360 * args.scale), 3),
        (gen_selective_subset_filtering, int(440 * args.scale), 2),
        (gen_detailed_explanation_and_summary, int(360 * args.scale), 2),
        (gen_multi_note_citations, int(320 * args.scale), 3),
        (gen_temporal_conflict, int(280 * args.scale), 3),
        (gen_relative_and_metadata_dates, int(320 * args.scale), 3),
        (gen_refusal_and_partial, int(420 * args.scale), 3),
        (gen_mode_isolation, int(180 * args.scale), 3),
        (gen_protocols, int(200 * args.scale), 3),
    ]

    sft_rows: list[dict[str, Any]] = []
    dpo_rows: list[dict[str, Any]] = []

    for gen_fn, count, dpo_stride in plan:
        for i in range(count):
            sft_ex, dpo_ex = gen_fn(rng)
            validate_sft_example(sft_ex)
            sft_rows.append(sft_ex)
            if i % dpo_stride == 0:
                dpo_rows.append(dpo_ex)

    rng.shuffle(sft_rows)
    rng.shuffle(dpo_rows)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    sft_path = args.out_dir / "sft_train.jsonl"
    dpo_path = args.out_dir / "dpo_train.jsonl"

    with sft_path.open("w", encoding="utf-8") as fh:
        for row in sft_rows:
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")
    with dpo_path.open("w", encoding="utf-8") as fh:
        for row in dpo_rows:
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")

    print(f"Wrote {len(sft_rows)} validated SFT examples -> {sft_path}")
    print(f"Wrote {len(dpo_rows)} validated DPO pairs    -> {dpo_path}")


if __name__ == "__main__":
    main()
