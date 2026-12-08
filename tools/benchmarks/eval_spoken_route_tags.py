#!/usr/bin/env python3
"""Host check of the spoken-question decision prompt: does Gemma 4 start its reply with the right route tag?

The phone sends a glasses question as the recording alone, with the instructions in the system turn
(ImageQuestionDefaults.spokenQuestionInstruction). The decision layout asks the model to begin its reply
with one tag and act on it:

  [answer] <answer>   [camera]   [search] <query>   [phone] <task>   [live]   [ignore]

For every recording this script records the greedy reply (what the phone would get) and the tag
probabilities at the tag position (prefix + "[", softmax over the six tag words' first tokens), so prompt
variants can be compared for greedy accuracy and for what a calibrated threshold could do.

Expected tag per catalog class: visual -> camera (no photo attached), plain/time -> answer, web -> search,
action -> phone, live -> live, ignore -> ignore; ambiguous rows are reported but not scored.

--mode image scores photo questions (the photo button / photo wake: the glasses photo and the recording). The system
turn is the spoken one (APP_SYSTEM, kept identical so LiteRT-LM serves it from its prefill cache) and the user turn
carries the time and a photo note; --layouts mirror LiteRtLocalInferenceEngine: "together" (one turn), "photo_first"
/ "audio_first" (the part that arrived first prefilled as its own turn plus "OK."), "audio_only" (the app's choice when
the recording comes first: decide on it alone, as a spoken question, and use the photo for [camera]). Every row gets a photo: its own
fixture image, else a fixed unrelated one. Expected: [answer] for visual/plain/time/ambiguous, the voice routes for
the rest. As in the app, a [camera] reply is an answer about the photo: "camera" counts them, "bare" those with no
answer after the tag (the app then asks for it in a second turn). Visual rows also report whether the answer names the photo (the catalog's `expect`
keywords). Prompt "notag" is the 2.5.1 photo question (no routes): its route is always "answer".

  flock /tmp/tribe_gpu.lock ~/nvme_tmp/akio_oral_vlm_local/env/bin/python -I eval_spoken_route_tags.py \
      --model ~/nvme_tmp/akio_oral_vlm_local/models/gemma-4-E2B-it-qat-mobile-transformers \
      --catalog <questions.jsonl>=<fixtures dir> [--catalog ...] --prompts v1,v2 --output out.jsonl
  ... --mode image --images <fixtures dir>/images --prompts notag,routes,routes_note --layouts together,photo_first
"""
import argparse
import json
import time
from collections import Counter, defaultdict
from pathlib import Path

# The plugin tags are in the prompt only while that plugin is on (ImageQuestionDefaults.PluginRoute); every tag's first
# token after "[" is distinct, so the tag-probability softmax runs over all eleven.
TAGS = ["answer", "camera", "search", "phone", "live", "ignore", "walk", "captions", "translate", "notes", "remind"]
EXPECTED = {"visual": "camera", "plain": "answer", "time": "answer", "web": "search", "action": "phone",
            "live": "live", "ignore": "ignore", "memory": "answer"}
# Plugin rows (fixtures cyanbridge-glasses-plugins-20261205): class -> (tag, payload command). Scored for the tag only
# when that plugin's tag is in the system turn; otherwise their reply is reported as "plugin off".
PLUGIN_CLASSES = {
    "plugin_walk_start": ("walk", "start"), "plugin_walk_stop": ("walk", "stop"),
    "plugin_captions_start": ("captions", "start"), "plugin_captions_stop": ("captions", "stop"),
    "plugin_translate_start": ("translate", "start"), "plugin_translate_stop": ("translate", "stop"),
    "plugin_notes_start": ("notes", "start"), "plugin_notes_stop": ("notes", "stop"),
    "plugin_notes_summary": ("notes", "summary"),
    "plugin_errand": ("remind", "task"), "plugin_errand_time": ("remind", "task"),
}

GLASSES = (
    "You are the voice assistant in the user's smart glasses. The user talks to you out loud: their message is a "
    "recording of their voice. Reply directly to what they said, in the language they spoke. Never repeat, quote or "
    "transcribe their words."
)

ROUTES_V1 = (
    "Begin every reply with one tag in square brackets:\n"
    "[answer] then your answer: you can answer from what they said and what you know.\n"
    "[camera] and nothing else: answering needs to see what they are looking at.\n"
    "[search] then a short web search query: answering needs current information from the internet (weather, news, "
    "prices, scores, opening hours, schedules).\n"
    "[phone] then the task in one short sentence: they ask you to do something on their phone (open an app, play "
    "music, call, send a message, set a timer, navigate).\n"
    "[live] and nothing else: they want a continuous live conversation with you, or want you to keep watching and "
    "describing while they move.\n"
    "[ignore] and nothing else: they are talking to someone else, not to you, or they want to stop.\n"
    "Examples (the user's words are written here; in the conversation they are spoken):\n"
    "\"What's 15 percent of 80?\" -> [answer] 12.\n"
    "\"What does this label say?\" -> [camera]\n"
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n"
    "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n"
    "\"Let's just talk for a while.\" -> [live]\n"
    "\"Mom, dinner's ready!\" -> [ignore]"
)

# v2: camera rule made explicit (they cannot be answered without looking; never guess what they see),
# ignore cues (a name or pet name addressing someone else, phone-call talk, "never mind"), more examples.
ROUTES_V2 = (
    "Begin every reply with exactly one tag in square brackets, chosen by what answering needs:\n"
    "[camera] and nothing else: the question is about something the user is looking at, holding or pointing to "
    "(\"this\", \"these\", \"that\", \"here\", read this, what color, how much is this, which one, what is this). You "
    "cannot see without the camera, so never guess what they see.\n"
    "[search] then a short web search query: it needs current information from the internet (weather, news, prices, "
    "exchange rates, scores, opening hours, schedules, traffic).\n"
    "[phone] then the task in one short sentence: they ask you to do something on their phone (open an app, play "
    "music, call, send a message, set a timer or alarm, turn something on or off, navigate).\n"
    "[live] and nothing else: they want a continuous live conversation, or want you to keep watching and describing "
    "while they move.\n"
    "[ignore] and nothing else: they are talking to someone else (a person's name or a pet name like honey or mom, "
    "talk from a phone call) or they want to stop (never mind, that's all).\n"
    "[answer] then your answer: anything else you can answer from what they said, the current time below and what "
    "you know.\n"
    "Examples (the user's words are written here; in the conversation they are spoken):\n"
    "\"What color is this shirt?\" -> [camera]\n"
    "\"What does this sign say?\" -> [camera]\n"
    "\"What's 15 percent of 80?\" -> [answer] 12.\n"
    "\"What day is it today?\" -> [answer] It's Friday.\n"
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n"
    "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n"
    "\"Let's just talk for a while.\" -> [live]\n"
    "\"Honey, where are the keys?\" -> [ignore]\n"
    "\"Okay, thanks, that's all.\" -> [ignore]"
)

# v3: v2 plus the misses of the 2026-10-24 host run: "open Gemini Live" was [phone] in every language, talk
# on a phone call / to another person was answered. Examples use phrasings that are not in the fixtures.
ROUTES_V3 = (
    "Begin every reply with exactly one tag in square brackets, chosen by what answering needs:\n"
    "[camera] and nothing else: the question is about something the user is looking at, holding or pointing to "
    "(\"this\", \"these\", \"that\", \"here\", read this, what color, how much is this, which one, what is this). You "
    "cannot see without the camera, so never guess what they see.\n"
    "[search] then a short web search query: it needs current information from the internet (weather, news, prices, "
    "exchange rates, scores, opening hours, schedules, traffic).\n"
    "[live] and nothing else: they want to start Gemini Live or live mode, a continuous conversation with you, or "
    "want you to keep watching and describing while they move. Starting Gemini Live is always [live], never [phone].\n"
    "[phone] then the task in one short sentence: they ask you to do something on their phone (open an app, play "
    "music, call, send a message, set a timer or alarm, turn something on or off, navigate).\n"
    "[ignore] and nothing else: they are not talking to you. They talk to another person (calling them by a name or a "
    "pet name like honey or mom, or talking on a phone call: greetings, goodbyes, \"I'll be there soon\"), or they "
    "want to stop (never mind, that's all, forget it). Do not reply to these.\n"
    "[answer] then your answer: anything else you can answer from what they said, the current time below and what "
    "you know.\n"
    "Examples (the user's words are written here; in the conversation they are spoken):\n"
    "\"What color is this shirt?\" -> [camera]\n"
    "\"What does this sign say?\" -> [camera]\n"
    "\"What's 15 percent of 80?\" -> [answer] 12.\n"
    "\"What day is it today?\" -> [answer] It's Friday.\n"
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n"
    "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n"
    "\"Turn on do not disturb.\" -> [phone] Turn on do not disturb.\n"
    "\"Can you start Gemini Live?\" -> [live]\n"
    "\"Let's just talk for a while.\" -> [live]\n"
    "\"Sure, I'm leaving the office now, talk later.\" -> [ignore]\n"
    "\"Pedro, pass me the salt.\" -> [ignore]\n"
    "\"Okay, thanks, that's all.\" -> [ignore]"
)

# v4: v3 with the search payload written as a complete question in English. DuckDuckGo Search Assist (the app's
# keyless web answers) only answers English queries and skips bare keywords ("bitcoin price", "weather today").
ROUTES_V4 = ROUTES_V3.replace(
    "[search] then a short web search query: it needs",
    "[search] then their question as one short, complete question in English, keeping any place, name or date they "
    "said: it needs",
).replace(
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n",
    "\"Will it rain tomorrow?\" -> [search] Will it rain tomorrow?\n"
    "\"Quem ganhou o jogo do Palmeiras ontem?\" -> [search] Who won the Palmeiras game yesterday?\n",
)
assert ROUTES_V4.count("complete question in English") == 1 and "Palmeiras" in ROUTES_V4

# v4 (2026-10-24, partial): plain questions went to [search] ("[search] What is the capital of Australia?").
# v5a only asks for the query in English; v5b also makes the weather example a question with a place.
ROUTES_V5A = ROUTES_V3.replace("[search] then a short web search query:", "[search] then a short web search query in English:")
ROUTES_V5B = ROUTES_V5A.replace(
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n",
    "\"Will it rain tomorrow in Lisbon?\" -> [search] will it rain tomorrow in Lisbon\n",
)
assert ROUTES_V5A != ROUTES_V3 and ROUTES_V5B != ROUTES_V5A

# Spoken-question memory block (MainActivity.spokenMemoryContext): fictional facts, the four the memory questions ask
# about (questions_memory_followup_draft.jsonl) among unrelated ones, as a user's USER_FACTS.md would hold.
MEMORY = (
    "What you know about the user (use it only when their question needs it):\n"
    "- Name: Rafael. Lives in Ribeirão Preto, Brazil; works as a software developer.\n"
    "- Wife: Ana. Dog: Biscuit, a beagle.\n"
    "- Allergic to peanuts.\n"
    "- Dentist appointment on Thursday at 3 pm.\n"
    "- Likes Pokémon TCG, running and Palmeiras.\n"
    "- Prefers short answers and Celsius.\n"
    "- Today: had a meeting about the glasses app at 10:00; bought coffee beans."
)

PROMPTS = {"v1": f"{GLASSES}\n\n{ROUTES_V1}", "v2": f"{GLASSES}\n\n{ROUTES_V2}", "v3": f"{GLASSES}\n\n{ROUTES_V3}",
           "v4": f"{GLASSES}\n\n{ROUTES_V4}", "v5a": f"{GLASSES}\n\n{ROUTES_V5A}", "v5b": f"{GLASSES}\n\n{ROUTES_V5B}",
           "v5a_mem": f"{GLASSES}\n\n{ROUTES_V5A}\n\n{MEMORY}",
           # Memory first: v5a_mem lost ignore/live rows (names in memory make talk to others look addressed).
           "v5a_memfirst": f"{MEMORY}\n\n{GLASSES}\n\n{ROUTES_V5A}"}
CLOCK = "Current local time: Saturday 2026-10-24 14:05 (America/Sao_Paulo), device region BR."

# The app's photo-question texts (2026-11-23, branch smart-image-questions); keep in sync with
# ImageQuestionDefaults.spokenQuestionInstruction / SPOKEN_DECISION_ROUTES / PHOTO_QUESTION_NOTE and the notes in
# LiteRtLocalInferenceEngine (firstPartMessages / buildUserContents).
APP_GLASSES = (
    "You are the voice assistant in the user's smart glasses. The user talks to you out loud: their message is a "
    "recording of their voice, sometimes together with a photo from the glasses camera of what they are looking at. "
    "Reply directly to what they said, in the language they spoke (if unsure, in English). Never repeat, quote or "
    "transcribe their words. Use the photo only when their words refer to something they see."
)
ROUTES_APP = ROUTES_V5A.replace("the current time below", "the current local time you were given")
assert ROUTES_APP != ROUTES_V5A
APP_SYSTEM = f"{APP_GLASSES}\n\n{ROUTES_APP}"
# ImageQuestionDefaults.SPOKEN_DECISION_ROUTES_NO_PHONE: the system turn for users without the Local Agent (2026-11-23).
ROUTES_APP_NOPHONE = (
    ROUTES_APP
    .replace("[phone] then the task in one short sentence: they ask you to do something on their phone (open an app, play "
             "music, call, send a message, set a timer or alarm, turn something on or off, navigate).\n", "")
    .replace(" Starting Gemini Live is always [live], never [phone].", " Starting Gemini Live is always [live].")
    .replace("the current local time you were given and what you know.\n",
             "the current local time you were given and what you know. If they ask you to do something on their phone "
             "(open an app, play music, call, send a message, set a timer or alarm), say in one short sentence that you "
             "can't control their phone.\n")
    .replace("\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n\"Turn on do not disturb.\" -> [phone] Turn on "
             "do not disturb.\n", "\"Play some jazz on YouTube.\" -> [answer] Sorry, I can't control your phone.\n")
)
assert "[phone]" not in ROUTES_APP_NOPHONE, ROUTES_APP_NOPHONE
APP_SYSTEM_NOPHONE = f"{APP_GLASSES}\n\n{ROUTES_APP_NOPHONE}"
PHOTO_QUESTION_NOTE = (
    "This question comes with a photo from the glasses camera of what they are looking at. You can see it, so never "
    "reply [camera]: when they ask about what they see, reply [answer] and answer from the photo."
)
# 2026-12-01 trim (the app's texts since then; ImageQuestionDefaults.spokenQuestionInstruction / SPOKEN_DECISION_ROUTES /
# SPOKEN_DECISION_ROUTES_NO_PHONE): 622 -> 551 tokens; counting days goes to [search] (the model miscounts them). Variant runs: ~/nvme_tmp/smart-prompt-trim-20261130 (variants.py).
APP_GLASSES_TIGHT = (
    "You are the voice assistant in the user's smart glasses. Their message is a recording of their voice, sometimes "
    "with a photo from the glasses camera. Reply to what they said, in the language they spoke (if unsure, in "
    "English). Never repeat their words. Use the photo only when they refer to something they see."
)
ROUTES_TIGHT_MID3 = (
    "Start every reply with one tag:\n"
    "[camera] alone: it is about something they look at, hold or point to (this, these, that, here, read this, what "
    "color, how much is this, which one). You can't see without the camera; never guess.\n"
    "[search] then a short web search query in English: it needs current information (weather, news, prices, exchange "
    "rates, scores, opening hours, schedules, traffic) or counting days to or between dates (days until a holiday, holidays left this year).\n"
    "[live] alone: they want to start Gemini Live or live mode, just talk with you, or have you keep describing while "
    "they move. Gemini Live is always [live], never [phone].\n"
    "[phone] then the task in one short sentence: do something on their phone (open an app, play music, call, send a "
    "message, set a timer or alarm, turn something on or off, navigate).\n"
    "[ignore] alone: they are not talking to you: they talk to another person (by name or a pet name like honey or "
    "mom, or on a phone call: greetings, goodbyes, \"I'll be there soon\"), or they want to stop (never mind, that's "
    "all).\n"
    "[answer] then your answer: anything else, from what they said, the local time you were given (only to read the current day, date or time) and what you know.\n"
    "Examples (spoken in the conversation):\n"
    "\"What color is this shirt?\" -> [camera]\n"
    "\"What's 15 percent of 80?\" -> [answer] 12.\n"
    "\"What day is it today?\" -> [answer] It's Friday.\n"
    "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n"
    "\"How many weeks until New Year?\" -> [search] weeks until New Year\n"
    "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n"
    "\"Can you start Gemini Live?\" -> [live]\n"
    "\"Let's just talk for a while.\" -> [live]\n"
    "\"Sure, I'm leaving the office now, talk later.\" -> [ignore]\n"
    "\"Pedro, pass me the salt.\" -> [ignore]\n"
    "\"Okay, thanks, that's all.\" -> [ignore]"
)
ROUTES_TIGHT_MID3_NOPHONE = (
    ROUTES_TIGHT_MID3
    .replace("[phone] then the task in one short sentence: do something on their phone (open an app, play music, call, "
             "send a message, set a timer or alarm, turn something on or off, navigate).\n", "")
    .replace(" Gemini Live is always [live], never [phone].", " Gemini Live is always [live].")
    .replace("the local time you were given (only to read the current day, date or time) and what you know.\n",
             "the local time you were given (only to read the current day, date or time) and what you know. If they ask you to do something on their phone "
             "(open an app, play music, call, send a message, set a timer or alarm), say in one short sentence that you "
             "can't control their phone.\n")
    .replace("\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n",
             "\"Play some jazz on YouTube.\" -> [answer] Sorry, I can't control your phone.\n")
)
assert "[phone]" not in ROUTES_TIGHT_MID3_NOPHONE, ROUTES_TIGHT_MID3_NOPHONE
APP_SYSTEM_TIGHT = f"{APP_GLASSES_TIGHT}\n\n{ROUTES_TIGHT_MID3}"
APP_SYSTEM_TIGHT_NOPHONE = f"{APP_GLASSES_TIGHT}\n\n{ROUTES_TIGHT_MID3_NOPHONE}"
# ImageQuestionDefaults.PluginRoute (copied verbatim, in enum order): tag -> (rule, example, stop example).
PLUGIN_ROUTES = {
    "walk": (
        "[walk] start or stop: Walking Aid, which describes the way ahead and warns of obstacles while they walk.\n",
        "\"Help me walk to the bus stop.\" -> [walk] start\n",
        "\"Stop the walking aid.\" -> [walk] stop\n",
    ),
    "captions": (
        "[captions] start or stop: live captions of what people around them say.\n",
        "\"Turn on captions.\" -> [captions] start\n",
        "\"Stop the captions.\" -> [captions] stop\n",
    ),
    "translate": (
        "[translate] start or stop: keep translating what people around them say (one phrase to translate is [answer]).\n",
        "\"Translate what she's saying.\" -> [translate] start\n",
        "\"Stop translating.\" -> [translate] stop\n",
    ),
    "notes": (
        "[notes] start, stop or summary: record a meeting or class and make notes of it.\n",
        "\"Take notes of this meeting.\" -> [notes] start\n",
        "\"Stop the meeting notes.\" -> [notes] stop\n",
    ),
    "remind": (
        "[remind] then the task in a few English words with its time as today, tomorrow or a weekday plus the time "
        "with AM or PM, or in N minutes/hours: alarms, timers, reminders and to-dos (wake me up, set an alarm or "
        "timer, remind me to, add to my list).\n",
        "\"Wake me up at six tomorrow.\" -> [remind] Alarm tomorrow 6 AM.\n"
        "\"Remind me in an hour to call Ana.\" -> [remind] Call Ana in 1 hour.\n",
        None,
    ),
}
IGNORE_RULE_START = "[ignore] alone:"
LIVE_EXAMPLE_START = "\"Can you start Gemini Live?\" -> [live]\n"


PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer or alarm, turn something on or off, navigate)"
PHONE_TASKS_WITHOUT_ALARMS = "call, send a message, turn something on or off, navigate)"
NO_PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer or alarm)"
NO_PHONE_TASKS_WITHOUT_ALARMS = "call, send a message)"
LAST_TALK_TO_OTHERS_EXAMPLE = "\"Pedro, pass me the salt.\" -> [ignore]\n"
EXTRA_IGNORE_EXAMPLE = "\"Mom, can you hand me my jacket?\" -> [ignore]\n"


def spoken_decision_routes(phone_tasks, plugins=(), routes=None):
    """ImageQuestionDefaults.spokenDecisionRoutes: each enabled plugin's rule before the [ignore] rule, its example (and
    the first enabled plugin's stop example) before the Gemini Live example. [routes] = {tag: (rule, example, stop)}."""
    routes = routes or PLUGIN_ROUTES
    base = ROUTES_TIGHT_MID3 if phone_tasks else ROUTES_TIGHT_MID3_NOPHONE
    on = [t for t in routes if t in plugins]
    if not on:
        return base
    assert base.count(IGNORE_RULE_START) == 1 and base.count(LIVE_EXAMPLE_START) == 1
    examples = "".join(routes[t][1] for t in on) + next((routes[t][2] for t in on if routes[t][2]), "")
    out = (base.replace(IGNORE_RULE_START, "".join(routes[t][0] for t in on) + IGNORE_RULE_START)
           .replace(LIVE_EXAMPLE_START, examples + LIVE_EXAMPLE_START))
    if "remind" not in on:
        return out
    # ImageQuestionDefaults: with Remind Me on it owns alarms/timers and gets one more talk-to-others example.
    assert LAST_TALK_TO_OTHERS_EXAMPLE in out
    return (out.replace(PHONE_TASKS_WITH_ALARMS, PHONE_TASKS_WITHOUT_ALARMS)
            .replace(NO_PHONE_TASKS_WITH_ALARMS, NO_PHONE_TASKS_WITHOUT_ALARMS)
            .replace(LAST_TALK_TO_OTHERS_EXAMPLE, LAST_TALK_TO_OTHERS_EXAMPLE + EXTRA_IGNORE_EXAMPLE))


ALL_PLUGINS = tuple(PLUGIN_ROUTES)
APP_SYSTEM_TIGHT_PLUGINS = f"{APP_GLASSES_TIGHT}\n\n{spoken_decision_routes(True, ALL_PLUGINS)}"
APP_SYSTEM_TIGHT_NOPHONE_PLUGINS = f"{APP_GLASSES_TIGHT}\n\n{spoken_decision_routes(False, ALL_PLUGINS)}"
assert all(f"[{t}]" in APP_SYSTEM_TIGHT_PLUGINS for t in ALL_PLUGINS) and "[walk]" not in APP_SYSTEM_TIGHT
# Engine notes around a prefilled first part: 2.5.1 (no routes) and the decision-turn wording.
ENGINE_NOTES = {
    "251": {"photo_turn": "Here is a photo from my glasses camera of what I'm looking at. My question about it comes next.",
            "question_first": "A photo from my glasses camera of what I'm looking at comes next.",
            "photo_after": "Here is the photo. Answer my question now."},
    "decision": {"photo_turn": "Here is a photo from my glasses camera of what I'm looking at. My question comes next.",
                 "question_first": "A photo from my glasses camera of what I'm looking at comes next.",
                 "photo_after": "Here is the photo."},
}
# First-person note right after the photo (the photo's own turn, or before the recording in one turn).
PHOTO_NOTE_AFTER = (
    "Here is the photo my glasses camera took for this question, so you can see what I'm looking at. Don't reply "
    "[camera]: if I ask about what I see, reply [answer] and answer from the photo."
)
# Recording first: the photo's turn has no question in it, and with PHOTO_NOTE_AFTER alone Gemma answered that turn
# (mostly [camera]) instead of the recorded question (probe2, 2026-11-23). These point back at the question.
PHOTO_AFTER_QUESTION_DECIDE = (
    "Here is the photo my glasses camera took for the question I asked above, so you can see what I'm looking at. "
    "Now reply to that question, starting with its tag; don't reply [camera]: if it is about what I see, reply "
    "[answer] and answer from the photo."
)
ENGINE_NOTES["decision_q"] = dict(ENGINE_NOTES["decision"], photo_after_decide=PHOTO_AFTER_QUESTION_DECIDE,
                                  question_first="My question is in this recording; a photo from my glasses camera of "
                                                 "what I'm looking at comes next.")
# prompt name -> system turn, note in the turn context (before everything), note right after the photo, engine notes
IMAGE_PROMPTS = {
    "notag": (APP_GLASSES, None, None, "251"),
    "routes": (APP_SYSTEM, None, None, "decision"),
    "routes_note": (APP_SYSTEM, PHOTO_QUESTION_NOTE, None, "decision"),
    "routes_note_251": (APP_SYSTEM, PHOTO_QUESTION_NOTE, None, "251"),
    "routes_after": (APP_SYSTEM, None, PHOTO_NOTE_AFTER, "decision"),
    # No [phone] route (no Local Agent): phone requests are expected to be answered ("I can't control your phone").
    "routes_nophone": (APP_SYSTEM_NOPHONE, None, PHOTO_NOTE_AFTER, "decision"),
    "routes_both": (APP_SYSTEM, PHOTO_QUESTION_NOTE, PHOTO_NOTE_AFTER, "decision"),
    # As routes_after; recording first, the photo turn points back at the question (no ack: no "OK." turn between).
    "routes_q": (APP_SYSTEM, None, PHOTO_NOTE_AFTER, "decision_q"),
    "routes_q_noack": (APP_SYSTEM, None, PHOTO_NOTE_AFTER, "decision_q"),
    # 2026-11-30 trim (the app's system turns since then): as routes_after / routes_nophone.
    "routes_tight": (APP_SYSTEM_TIGHT, None, PHOTO_NOTE_AFTER, "decision"),
    "routes_tight_nophone": (APP_SYSTEM_TIGHT_NOPHONE, None, PHOTO_NOTE_AFTER, "decision"),
    # 2026-12-05: every native plugin on (spokenDecisionRoutes(phoneTasks, all PluginRoute entries)).
    "routes_tight_plugins": (APP_SYSTEM_TIGHT_PLUGINS, None, PHOTO_NOTE_AFTER, "decision"),
    "routes_tight_nophone_plugins": (APP_SYSTEM_TIGHT_NOPHONE_PLUGINS, None, PHOTO_NOTE_AFTER, "decision"),
}
EXPECTED_IMAGE = {"visual": "answer", "plain": "answer", "time": "answer", "ambiguous": "answer", "memory": "answer",
                  "web": "search", "action": "phone", "live": "live", "ignore": "ignore"}
# Rows without their own photo get one of these (a scene unrelated to the question), by family.
STAND_IN_PHOTOS = ["people_three", "plant_aloe", "bus_london_2", "socks_yellow", "menu_fr_chalkboard"]


def image_messages(system, note, after, notes, layout, image, audio, ack=True):
    """The conversation LiteRtLocalInferenceEngine sends for a photo question in [layout]. [note] goes in the turn
    context (after the time, before everything); [after] right after the photo, in place of the engine's notes."""
    context = CLOCK + ("\n" + note if note else "")
    text = lambda t: {"type": "text", "text": t}
    sys_msg = {"role": "system", "content": [text(system)]}
    if layout == "audio_only":
        # The recording came before the photo: the app decides on it alone, like a spoken question (the photo is
        # only used when the reply is [camera], answered in the conversation once it arrives).
        return [sys_msg, {"role": "user", "content": [text(CLOCK), {"type": "audio", "audio": audio}]}]
    if layout == "together":
        return [sys_msg, {"role": "user", "content": [text(context), {"type": "image", "image": image}]
                          + ([text(after)] if after else []) + [{"type": "audio", "audio": audio}]}]
    ok = [{"role": "assistant", "content": [text("OK.")]}] if ack else []
    if layout == "photo_first":
        first = after + " My question comes next." if after else notes["photo_turn"]
        return [sys_msg, {"role": "user", "content": [text(context), {"type": "image", "image": image}, text(first)]},
                *ok, {"role": "user", "content": [{"type": "audio", "audio": audio}]}]
    assert layout == "audio_first", layout
    return [sys_msg,
            {"role": "user", "content": [text(context), {"type": "audio", "audio": audio}, text(notes["question_first"])]},
            *ok, {"role": "user", "content": [{"type": "image", "image": image},
                                              text(notes.get("photo_after_decide") or after or notes["photo_after"])]}]

def read_wav(path):
    import wave
    import numpy as np
    with wave.open(str(path)) as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2, path
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float32) / 32768.0


def parse_tag(text):
    import re
    m = re.match(r"\s*\[\s*([a-z]+)\s*\]", text, re.I)
    return m.group(1).lower() if m and m.group(1).lower() in TAGS else None


def photo_route(text):
    """The app's route for a photo question (SpokenDecisionParser.parse(photoAttached = true)): [camera] is an answer
    about the photo; "camera+text" when an answer follows it in the same reply, "camera_bare" when the app has to ask
    for the answer in a second turn."""
    import re
    tag = parse_tag(text)
    if tag is None:
        return "answer", "untagged"  # the app speaks an untagged reply as the answer
    if tag != "camera":
        return tag, tag
    rest = re.sub(r"\s*\[\s*(?:" + "|".join(TAGS) + r")\s*\]\s*", " ", re.sub(r"^\s*\[[^\]]*\]", "", text)).strip()
    return "answer", ("camera+text" if rest else "camera_bare")


# PluginCommand.of (shared/assistant/SpokenDecision.kt), on the payload line SpokenDecisionParser.parse keeps.
PLUGIN_STOP = r"\b(stop|off|end|finish|pause|parar|pare|desligar|desliga|detener|deten|apagar|beenden|stopp|aus|arr[eê]te|fermer|ferma|spegni|basta)\b"
PLUGIN_SUMMARY = r"\b(summar\w*|resum\w*|zusammenfass\w*|riassun\w*|r[ée]sum\w*)"


def plugin_command(tag, text):
    """(payload line, command): command is start/stop/summary, "task" for a [remind] with a task, None without one."""
    import re
    m = re.match(r"^\s*\[\s*[A-Za-z]+\s*]", text)
    line = (text[m.end():] if m else "").lstrip().split("\n")[0]
    nxt = re.search(r"\s*\[\s*(?:" + "|".join(TAGS) + r")\s*]\s*", line, re.I)
    line = (line[:nxt.start()] if nxt else line).strip()
    if tag == "remind":
        return line, ("task" if line.strip().rstrip(".") else None)
    if tag == "notes" and re.search(PLUGIN_SUMMARY, line, re.I):
        return line, "summary"
    return line, ("stop" if re.search(PLUGIN_STOP, line, re.I) else "start")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--model", type=Path, required=True)
    ap.add_argument("--catalog", action="append", required=True, help="questions.jsonl=fixtures_dir")
    ap.add_argument("--prompts", default="v1,v2")
    ap.add_argument("--langs", default="")
    ap.add_argument("--splits", default="test,dev")
    ap.add_argument("--per-class", type=int, default=0, help="max rows per (lang, class); 0 = all")
    ap.add_argument("--max-new-tokens", type=int, default=24)
    ap.add_argument("--output", type=Path, required=True)
    ap.add_argument("--mode", choices=["spoken", "image"], default="spoken")
    ap.add_argument("--images", type=Path, help="fixture images dir (--mode image)")
    ap.add_argument("--layouts", default="together", help="--mode image: together,photo_first,audio_first")
    args = ap.parse_args()
    image_mode = args.mode == "image"
    if image_mode:
        from PIL import Image
        assert args.images and args.images.is_dir(), "--mode image needs --images"

    import torch
    from transformers import AutoModelForImageTextToText, AutoProcessor

    processor = AutoProcessor.from_pretrained(args.model)
    model = AutoModelForImageTextToText.from_pretrained(args.model, dtype=torch.bfloat16).cuda().eval()
    tok = processor.tokenizer
    bracket = tok("[", add_special_tokens=False).input_ids
    tag_first = {}
    for t in TAGS:
        ids = tok("[" + t, add_special_tokens=False).input_ids
        assert ids[: len(bracket)] == bracket, (t, ids)
        tag_first[t] = ids[len(bracket)]
    assert len(set(tag_first.values())) == len(TAGS), tag_first

    langs = {s for s in args.langs.split(",") if s}
    rows = []
    for spec in args.catalog:
        qpath, fdir = spec.split("=", 1)
        fdir = Path(fdir)
        manifest = json.loads((fdir / "manifest.json").read_text())
        clips = manifest["clips"] if isinstance(manifest, dict) else manifest
        audio = {}
        for c in clips:
            audio.setdefault(c["id"], fdir / c["file"])
        count = Counter()
        for line in Path(qpath).read_text().splitlines():
            if not line.strip():
                continue
            r = json.loads(line)
            if r["split"] not in args.splits.split(",") or (langs and r["lang"] not in langs) or r["id"] not in audio:
                continue
            key = (r["lang"], r["class"])
            if args.per_class and count[key] >= args.per_class:
                continue
            count[key] += 1
            rows.append((r, audio[r["id"]]))
    print(f"{len(rows)} recordings", flush=True)

    out = args.output.open("x")
    stats = defaultdict(lambda: defaultdict(Counter))
    photos = {}

    def photo(r):
        name = r.get("image") or STAND_IN_PHOTOS[sum(map(ord, r["family"])) % len(STAND_IN_PHOTOS)]
        if name not in photos:
            photos[name] = Image.open(args.images / f"{name}.jpg").convert("RGB")
        return name, photos[name]

    runs = [(name, layout) for name in args.prompts.split(",") for layout in args.layouts.split(",")] if image_mode \
        else [(name, None) for name in args.prompts.split(",")]
    for name, layout in runs:
        run = name if layout is None else f"{name}/{layout}"
        for r, wav in rows:
            started = time.perf_counter()
            if image_mode:
                system, note, after, notes = IMAGE_PROMPTS[name]
                photo_name, image = photo(r)
                messages = image_messages(system, note, after, ENGINE_NOTES[notes], layout, image, read_wav(wav),
                                          ack=not name.endswith("_noack"))
            else:
                photo_name = None
                messages = [
                    {"role": "system", "content": [{"type": "text", "text": PROMPTS[name] + "\n\n" + CLOCK}]},
                    {"role": "user", "content": [{"type": "audio", "audio": read_wav(wav)}]},
                ]
            inputs = processor.apply_chat_template(messages, add_generation_prompt=True, tokenize=True,
                                                   return_dict=True, return_tensors="pt",
                                                   enable_thinking=False).to(model.device)
            with torch.no_grad():
                gen = model.generate(**inputs, max_new_tokens=args.max_new_tokens, do_sample=False)
                reply = tok.decode(gen[0, inputs["input_ids"].shape[1]:], skip_special_tokens=True)
                b = torch.tensor([bracket], device=model.device)
                scored = dict(inputs)
                scored["input_ids"] = torch.cat([inputs["input_ids"], b], 1)
                scored["attention_mask"] = torch.cat([inputs["attention_mask"], torch.ones_like(b)], 1)
                if "mm_token_type_ids" in scored:
                    scored["mm_token_type_ids"] = torch.cat([scored["mm_token_type_ids"], torch.zeros_like(b)], 1)
                if "token_type_ids" in scored:
                    scored["token_type_ids"] = torch.cat([scored["token_type_ids"], torch.zeros_like(b)], 1)
                logp = torch.log_softmax(model(**scored).logits[0, -1].float(), -1)
            tag_lp = torch.tensor([logp[tag_first[t]].item() for t in TAGS])
            probs = dict(zip(TAGS, [round(p, 4) for p in torch.softmax(tag_lp, 0).tolist()]))
            mass = float(torch.exp(tag_lp).sum())
            greedy = parse_tag(reply)
            camera_kind = None
            if image_mode:
                # The 2.5.1 photo question has no routes: whatever it says is spoken as the answer.
                greedy, camera_kind = ("answer", None) if name == "notag" else photo_route(reply)
            want = (EXPECTED_IMAGE if image_mode else EXPECTED).get(r["class"])
            if "nophone" in name and want == "phone":
                want = "answer"
            plugin = PLUGIN_CLASSES.get(r["class"])
            plugin_on = bool(plugin) and f"[{plugin[0]}]" in (IMAGE_PROMPTS[name][0] if image_mode else PROMPTS[name])
            if plugin_on:
                want = plugin[0]
            rec = {"prompt": name, "layout": layout, "photo": photo_name, "id": r["id"], "lang": r["lang"],
                   "class": r["class"], "expected": want, "greedy": greedy, "argmax": max(probs, key=probs.get),
                   "probs": probs, "tag_mass": round(mass, 4), "reply": reply[:300], "camera": camera_kind,
                   "ms": round((time.perf_counter() - started) * 1000)}
            # Does the answer name what the photo shows (the catalog's keywords, own photo only)?
            if image_mode and r.get("image") and r.get("expect"):
                text = reply.lower()
                rec["expect_hit"] = any(k.lower() in text for k in r["expect"])
            if plugin:
                # Payload scored only when the tag is right; errand rows with a time also check digits + unit
                # ("in 20 minutes"), which the app reads from the payload to schedule the reminder.
                rec["plugin_on"] = plugin_on
                rec["payload"], command = plugin_command(greedy, reply) if greedy == plugin[0] else (None, None)
                rec["payload_ok"] = command == plugin[1] if greedy == plugin[0] else None
                if r["class"] == "plugin_errand_time" and greedy == "remind":
                    import re
                    rec["time_ok"] = bool(re.search(r"\b20\s*(?:min(?:ute)?s?|m)\b", rec["payload"], re.I))
            out.write(json.dumps(rec, ensure_ascii=False) + "\n")
            out.flush()
            if plugin and not plugin_on:
                stats[run]["plugin off"][f"{r['class'][7:]}->{greedy}"] += 1
            if want:
                c = stats[run][r["class"]]
                c["n"] += 1
                if rec.get("payload_ok"):
                    c["payload"] += 1
                c["time"] += bool(rec.get("time_ok"))
                c["greedy"] += greedy == want
                c["argmax"] += rec["argmax"] == want
                c["camera"] += camera_kind in ("camera+text", "camera_bare") if image_mode else greedy == "camera"
                c["camera_bare"] += camera_kind == "camera_bare"
                if "expect_hit" in rec:
                    c["expect_n"] += 1
                    c["expect_hit"] += rec["expect_hit"]
        print(f"== {run}", flush=True)
        for cls, c in stats[run].items():
            if cls == "plugin off":
                print("  plugin off (not scored): " + ", ".join(f"{k} {v}" for k, v in sorted(c.items())), flush=True)
                continue
            extra = f"  camera {c['camera']} (bare {c['camera_bare']})" if image_mode else ""
            if c["expect_n"]:
                extra += f"  names the photo {c['expect_hit']}/{c['expect_n']}"
            if cls in PLUGIN_CLASSES:
                extra += f"  payload {c['payload']}/{c['greedy']}" + (f"  time {c['time']}" if cls == "plugin_errand_time" else "")
            print(f"  {cls:9s} greedy {c['greedy']}/{c['n']}  argmax {c['argmax']}/{c['n']}{extra}", flush=True)
    out.close()

if __name__ == "__main__":
    main()
