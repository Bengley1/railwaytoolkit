# PIS announcement scripts

Every passenger announcement the app can make, with the exact strings and where they
live. Punctuation is **written into the text** — nothing is rewritten before speaking —
so a comma here is a pause there, and station names such as *Tutbury and Hatton* are left
exactly as typed.

File: `app/src/main/java/uk/co/rg21/mileposts/mod/MainActivity.java`

`{name}`-style braces are the variables substituted at runtime; they are not spoken.

---

## 1. Welcome aboard (once per route)

`welcomeText(String dest)` — line ~3994

```
Welcome aboard this service, to, {dest}. We will be calling, at, {list}. The next station is, {first}.
```

- `{dest}` — destination station, brackets stripped by `speechName()` ("Preston (Lancs)" → "Preston")
- `{list}` — the booked stops ahead, joined by `spokenList()` (see below)
- `{first}` — the first of those stops
- If the route has no stops ahead, only the first sentence is spoken, ending at `{dest}.`

**Joining rule for the list** (`spokenList()`, line ~4017): `A, B, C, and, D`
— commas between items, and a comma either side of the final "and".

---

## 2. Approach call (about a mile out, once per stop)

Line ~3836

```
We are now approaching {name}.
```

At the terminus instead:

```
We are now approaching {name}, which is, our final stop. Thank you for travelling with us.
```

---

## 3. Arrival call (five seconds after stopping, once per stop)

Line ~3874

Terminus:

```
This is, {name}, our final stop. Thank you for travelling with us.
```

Ordinary stop:

```
This is, {name}. This is, the service, to, {dest}. The next station is, {onward}.
```

- The third sentence is omitted when the following station cannot be resolved.

---

## 4. Destination changed

`announcePatternChange()` — line ~3909

```
The destination of this train has changed. This train is now a service, to, {dest}.
```

---

## 5. Diversion (route changed)

```
This train has been diverted, and, will no longer call at, {removed}. This train will now call at, {kept}.
```

- The first clause is dropped if no stops were removed.
- `{removed}` and `{kept}` are lists, joined by the same `spokenList()` rule.

---

## 6. Stopping pattern changed (same route)

```
The stopping pattern of this train has changed. This train will now call additionally, at, {added}. This train will no longer call at, {removed}. This train will now call at, {kept}.
```

- Each sentence appears only if it has content: `{added}` when stops were added,
  `{removed}` when some were dropped, `{kept}` when there is still a pattern to state.

---

## 7. Not-stopping call (unrouted)

`notStoppingApproach()` — line ~2790, badge text rather than speech

```
Approaching {name}   0.8 mi (not stopping)
```

---

## Editing these

- Punctuation only affects pacing; the engine pauses at commas, full stops and ellipses.
- Station names come from the dataset and are never punctuated by the code, so a name
  containing "and" stays intact.
- `PisDbg` in logcat shows the finished text of every announcement
  (`PisDbg: say: …`), which is the quickest way to check what a change sounds like
  without a phone in your hand.
- The stopping list is the only place punctuation is generated rather than written
  literally; `spokenList()` is the single line to change if the "and" handling moves.
