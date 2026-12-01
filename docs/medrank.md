# MedRank edition

This is the AI Call CRM (tag `common-crm-v1` in `ssd7347/ai-call-crm`) set up for MedRank, a NEET UG
admission-counselling company. It keeps everything the common CRM has, including the real AI phone calls (Plivo, our
own speech engine and brain). Five things are added:

- **The "NEET UG counselling (MedRank)" starter pack** (`backend/src/main/resources/packs/neet_counselling.json`),
  listed first. It adds:
  - **Stages**: Counselling session booked, Registered for counselling, Choices filled, Seat allotted, Admitted.
  - **Custom fields**, with what the AI agent may say about each:

    | Field | The AI agent |
    |---|---|
    | Roll number (the NEET roll number) | never says it; the caller may prove who they are with it ("Ask to confirm"); its name leaves out "NEET" because the AI asks for it by name before the check |
    | Parent name, Category, Domicile state | never sent to the AI |
    | Course wanted, NEET score, NEET All India Rank, Counselling round, Choice filling deadline, Documents pending, Fee due, Fee due date, Reporting deadline | only after the caller has proved who they are |

  - **Call scripts** (drafts until approved): NEET enquiry follow-up, Counselling round reminder, Documents reminder,
    Counselling fee reminder, Reporting reminder after allotment. Each says it is an AI and that the call may be
    recorded, and nothing about why it calls until the identity check. The agent never promises or predicts a
    seat, college or cut-off, never advises which college to choose (a counsellor does), and hands anything about
    refunds, upgrading, resigning or exiting a seat to a person.
  - **Lead-list headings**: an imported list's own headings fill these fields. The full lists are under
    `headings` in the pack file.
    - "Roll No", "NEET Roll No" or "NEET UG Roll Number" fill the Roll number, which the identity check asks for.
      If a student's roll number is empty, the check asks only for their full name (`VoiceTools`: only questions
      with an answer on file are asked). Before this, a list whose roll numbers went into a field of their own
      left everyone with that weaker check. After an import, an amber note says how many students have a private
      detail but no roll number, and lists their rows: "2 people in this file have no Roll number, so the AI agent
      can check who they are only by their full name (rows 3, 5)." A student added or edited by hand gets the same
      amber note on their contact page until the roll number is filled in.
    - "Father's Name", "Mother Name" or "Guardian Name" fill Parent name. "Caste" or "Caste Category" fill
      Category. "Domicile" or "State" fill Domicile state. These three are never sent to the AI.
    - "NEET AIR", "NEET Rank", "NEET Marks", "Preferred Course", "Round", "Reporting Date", "Fee" and others fill
      the matching fields.
    - Nothing with "PG" in it is matched: a NEET PG rank or score becomes a field of its own and never fills the
      UG fields.
    - Bare "AIR", "Rank", "Score" or "Marks" are left out too, because they could be from a PG list. Map those
      by hand in the import preview when the list is a UG one.
    - When two columns fit one field ("Father's Name" and "Mother Name"), the second becomes its own field.
    - A new column that looks private never reaches the AI: an Aadhaar number, a parent's name or phone, date of
      birth, family income, disability. It starts as "Never read out", and the import says so.
  - **Knowledge-base answers** (switched off until filled in): what MedRank does, the counselling fee, "Can you
    guarantee a seat?" (no), the next counselling round, the documents needed, and how to book a counsellor.
- **The reason guard knows NEET calls.** Before the identity check, the agent may not say NEET, counselling,
  choice filling, an allotted seat, a rank, a score or cut-off, a college, MBBS or BDS, or documents, unless the
  opening, an identity question or the caller used the word first (`FactGuard.REASON_WORDS`). The company's name
  "MedRank" does not count as "rank".
- **A promised seat is never spoken.** The scripts tell the agent never to promise a seat, and the CRM also checks
  every reply before the caller hears it (`FactGuard.promises`, see "Never promising a result" in
  `docs/voice-agent.md`). The checked replies include "Don't worry, you will definitely get a seat", "Your admission
  is guaranteed" and "an assured seat". The pack's own honest answer, "No one can guarantee a seat", passes. On a
  promise the model is asked again; if it promises again, a person takes over.
- **The browser-tab icon is MedRank's shield** (`frontend/src/app/favicon.ico`, cropped from the MedRank Academy
  logo). The logo in the menu and on the login page is a setting, not code: upload the shield in **Company
  settings** (PNG, JPEG or WebP, up to 300 KB). The full logo with its words is too small to read there.
- **The website is in the logo's colours**: a pale mint background, deep green text, and a green-to-teal
  login panel (`frontend/src/app/globals.css`). Set the **brand colour** in Company settings to the logo green
  `#0a7a40`, so that buttons and highlights match. Every text colour passes WCAG AA contrast.

## Setting it up

Follow `docs/new-customer-setup.md`, with these choices:

1. **Company settings**: company name MedRank, the agent's name, brand colour `#0a7a40`, contacts called "Student",
   and the logo (the shield).
2. **Starter pack**: load "NEET UG counselling (MedRank)".
3. **Fill in the [placeholders]** in the six answers (services, packages and fees, round dates, the documents list,
   how to book) and switch them on. Check the round dates against the official MCC and state counselling notices
   before each round.
4. **Rewrite the five scripts** in MedRank's own words, have the compliance adviser read the opening lines, and
   approve them.
5. **Import** the lead lists (Excel or CSV). Record consent to AI calls only for lists whose students or parents
   agreed to be called by an AI assistant (`docs/compliance-checklist.md`, 3.2). Put NEET details in their fields:
   a NEET PG candidate's details do not belong in the NEET UG score and rank fields.
6. **First real call and pilot**: `docs/first-real-call.md`, then a pilot of 20 to 50 students with every
   transcript read.

## Not changed

The brain was trained on the common CRM's kinds of calls (clinic, loans, education, insurance, property), not on
NEET counselling. Test every NEET script in the **Test console** before approving it.

The training kit plays NEET calls as what they are:
- **Kinds of call:** the enquiry follow-up is an enquiry call and the fee reminder a payment call. The round, documents
  and reporting reminders are **deadline** calls: a date the company does not set, so the agent never offers to move
  it and passes a student who cannot make it to a counsellor, with a call-back.
- **Details:** each call tells the details it is about (for example the pending documents), not the student's score or
  rank.
- **Measuring the brain on NEET calls** (none of them was in its training): `python evaluate.py --model <model>
  --industry neet_counselling` runs every situation of the five scripts once (59 calls) into its own results file. On
  Google Colab, `training/out/test-neet-on-colab.ipynb` (made by `python make_colab_bundle.py`) runs it with round
  4's model in about 20 minutes.
