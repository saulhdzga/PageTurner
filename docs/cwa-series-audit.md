# CWA library: series metadata audit

**Source:** `GET https://books.saulhdz.dev/ingest/meta` — HTTP 200, 115 books, `position_source: kosync`.
**Mode:** read-only. No book, file, or database row was modified.
**Date:** 2026-11-02

## Scope and limits

The endpoint returns `id, title, series, series_index, pubdate, authors, position`. It does **not** expose
formats, file paths, publishers, or editions, so:

- duplicate *editions* of the same work cannot be detected with certainty, only inferred from titles;
- a book that exists as both EPUB and MOBI looks like one row;
- "missing" means "no row whose title maps to that work", which can miss a differently-titled translation.

Series claims below are checked against Halopedia/ISFDB (Halo), Macmillan/Penguin Random House (Dune, Expanse),
and the authors' own bibliographies. Where I could not verify something I say so instead of guessing.

---

## 1. Series inventory

115 books: 99 in a named series, 16 with an empty `series`.

| # | Series | Books | `series_index` present | Gaps / anomalies |
|---|---|---|---|---|
| 1 | Halo | 27 | 1–11, 13, 15, 16, 16.5, 23–26, 29–30, 30.5, 31–34, 36 | gaps 12, 14, 17–22, 27, 28, 35; flat scale mixing 5 sub-series + 2 anthologies |
| 2 | Dune | 12 | 1–8 + 5.5, 7.5, 8.5, 8.6 | 4 non-novel items occupy fractional slots |
| 3 | The Expanse | 10 | 0.1, 0.5, 1–8 | missing 9 (the finale) |
| 4 | La Cultura | 7 | 1–7 | missing 8, 9, 10 |
| 5 | Canción de hielo y fuego | 6 | 1–5 + 5.5 | 5.5 is a sample chapter, not a book |
| 6 | Los cantos de Hyperion | 6 | 1–5 + 2.5 | 2.5 is an omnibus duplicating 1–2 |
| 7 | Red Rising | 6 | 1–6 | complete for published novels |
| 8 | Saga de Rama | 4 | 1–4 | complete |
| 9 | Halo - Forerunner | 3 | 1–3 | #3 is the wrong book; #3 slot empty |
| 10 | La guerra interminable | 3 | 1–3 | complete (see note: 2 is a thematic companion) |
| 11 | Odisea espacial | 3 | 1–3 | missing 4 |
| 12 | Sprawl | 3 | 1–3 | complete |
| 13 | Trilogía de los Tres Cuerpos | 3 | 1–3 | complete |
| 14 | Daemon | 2 | 1–2 | complete |
| 15 | Legendarium | 2 | 4–5 | numbering starts at 4; umbrella name, not a series |
| 16 | Herederos del tiempo | 1 | 1 | series has 3 published novels |
| 17 | Jack Reacher | 1 | 1 | series has 30+; only non-SF/F entry |
| — | *(no series)* | 16 | all 16 carry a stale index | 7 with absurd indexes 40–327 |

**Case / whitespace / punctuation variants: none.** I normalised all 17 names (casefold, strip, collapse
whitespace, strip trailing punctuation) and found no collisions. `Halo` and `Halo - Forerunner` are distinct
on purpose. Naming is internally consistent; the problem is structural, not cosmetic.

**Titles with a redundant franchise prefix:** `Halo: Cryptum` and `Dune: Las aguas de Kanly` are the only two
that repeat the series name. Cosmetic, but it breaks alphabetical grouping inside those series.

---

## 2. Defects, with evidence

### D1 — Empty series, orphan `series_index` (7 books with nonsense indexes)

`series_index` is a column on `books`, independent of the `books_series_link` join. Clearing a series leaves
the index behind. Every one of the 16 ungrouped books still carries one:

| id | Title | orphan index |
|---|---|---|
| 3 | Espacio Revelación | 40 |
| 8 | La era del diamante | 101 |
| 31 | Criptonomicón | 148 |
| 13 | Casa de soles | 158 |
| 59 | El marciano | 247 |
| 63 | Artemisa | 284 |
| 70 | Proyecto Hail Mary | 327 |
| 4, 9, 37, 38, 39, 40, 81, 82, 117 | Snow Crash, Accelerando, El ladrón cuántico, … | 1 |

The seven large values are all by Nova/Solaris-house authors (Reynolds, Stephenson, Weir). `fix-series.py`
defines `IMPRINTS = {"Nova", "Solaris Ficción"}` and clears them with `--field series:` only — it never clears
`series_index`. That is consistent with what the data shows, though I cannot prove the script produced it.

**Impact:** any future sort that falls back to `series_index` will order these seven by 40→327 for no reason.
`fix-series.py` should also emit `--field series_index:` when clearing an imprint.

### D2 — Halo uses one flat 1–36 scale for five different sub-series

27 books share `series = "Halo"` with indexes spread over 1–36 and eleven gaps. Three of the gaps are
explainable, eight are not:

| Gap | Best explanation | Confidence |
|---|---|---|
| 12 | `Halo: Shadow of Intent` (Staten, Dec 2015) — absent from the library | high: sits exactly between Saint's Testimony (10) and Envoy (13) in release order |
| 14 | unknown — nothing was published between Envoy (Apr 2017) and Retribution (Sep 2017) | cannot map |
| 17–22 | unknown — six slots between Legacy of Onyx (Nov 2017) and Bad Blood (Jun 2018); possibly comics (`Rise of Atriox`, `Collateral Damage`, `Tales from Slipspace`) | speculation, not evidence |
| 27–28 | unknown | cannot map |
| 35 | unknown | cannot map |

The scale is not reproducible from Halopedia, ISFDB, or Simon & Schuster's numbering. It cannot be repaired by
filling gaps; it has to be replaced. That is also what the owner asked for.

### D3 — Two books sit outside publication order inside Halo

- `Evoluciones` (id 119, 2009 anthology) is at **34**, after 2025's *Trono vacío*.
- `Fracturas` (id 118, 2016 anthology) is at **36**.
- `El protocolo rubicón` (id 100, Aug 2022) is at **30.5** — between a March 2021 and an October 2021 book.
  `fix-series.py`'s own comment calls it "newest in the series", which is false: *Epitafio* (2024) and
  *Trono vacío* (2025) are newer and already on disk.

### D4 — Halo - Forerunner is wrong in exactly the way the owner described

| Position | Book | Reality |
|---|---|---|
| 1 | `Halo: Cryptum` (Greg Bear, 2011) | correct, Forerunner Saga #1 |
| 2 | `Primordio` (Greg Bear, 2012) | correct, Forerunner Saga #2 |
| 3 | `Dictámenes mortales` (Karen Traviss, 2014) | **misplaced** — this is *Halo: Mortal Dictata*, Kilo-Five Trilogy #3 |

Forerunner Saga #3, *Halo: Silentium* (Greg Bear, March 2013), is **not in the library**. Confirmed against
Halopedia and the publisher's own series page: the saga is Cryptum / Primordium / Silentium, all Bear.

The misplacement is detectable from the author field alone: Bear, Bear, Traviss.

### D5 — Duplicate content recorded as a series entry

`Los cantos de Hyperion` (id 23, 2008) sits at **2.5** in a series whose first two novels are already present
at 1 and 2. The title is the series name, which is the signature of an omnibus. Whichever it collects (1–2 or
all four), it duplicates content and should not occupy a reading-order slot.

### D6 — A sample chapter is filed as book 5.5

`Arianne` (id 84, dated 2016-07-31) is the Arianne Martell sample chapter Martin posted on georgerrmartin.com
on 10 May 2016, replacing the Alayne sample. It has no ISBN and was never published as a book. It is currently
`Canción de hielo y fuego` #5.5, i.e. presented as the next thing to read after *Danza de dragones*.

### D7 — `Legendarium` is an umbrella, and its numbering is broken

*El Hobbit* is 4, *El Señor de los Anillos* is 5, and there is nothing at 1–3. There is no published
"Legendarium" series with that numbering; it is a fan/informal term for Tolkien's Legendarium. The two entries
are also the only ones that would make sense as 1 and 2.

### D8 — Dune mixes novels, collections, and a comic into one numeric scale

The six Frank Herbert novels are correct (1–6). *Hunters* (7) and *Sandworms* (8) are the Brian Herbert /
Kevin J. Anderson continuation of the "Dune 7" outline, so placing them after *Chapterhouse* is defensible.

The fractional entries are not novels:

| Index | Title | What it actually is |
|---|---|---|
| 5.5 | El camino hacia Dune | *The Road to Dune* (2005) — collection: cut chapters, correspondence, short stories |
| 7.5 | Tesoro en la arena | *Dune: Treasure in the Sand* — short story |
| 8.5 | Las aguas de Kanly | *Dune: The Waters of Kanly* — Boom! comic miniseries (2022), not prose |
| 8.6 | Las arenas de Dune | *Sands of Dune* (2022) — short-story collection; the 2025 date is the Spanish edition |

A 6-novel arc plus two novels plus four extras on one scale means the series length is unreadable at a glance.
If the owner ever adds the Prelude/Legends/Schools/Caladan books, this scale becomes unusable.

### D9 — Single-book series that are actually multi-book

- `Herederos del tiempo` (id 15) — *Children of Time*; the series has *Children of Ruin* and *Children of
  Memory* (Spanish: *Herederos del caos*, *Herederos del recuerdo*), plus *Children of Strife* (2026).
- `El ladrón cuántico` (id 37) — *The Quantum Thief*, Jean le Flambeur #1; two sequels exist. Currently has
  **no series at all**.
- `Espacio Revelación` (id 3) — *Revelation Space* #1; three more books in that universe. Currently has **no
  series at all**, just an orphan index of 40.
- `Visión ciega` (id 40) — *Blindsight*; *Echopraxia* is the companion novel. Optional.
- `Jack Reacher` (id 80) — 1 of 30+. Not SF/F; probably deliberate.

### D10 — A publication date that will corrupt any date-based ordering

`Inversiones` (id 46) is dated **2012-01-26**; *Inversions* was published in **1998**. 2012 is the Spanish
edition. It sits at index 6, between *Excession* (1995) and *A barlovento* (1999), so today it is correct —
but `fix-series.py`'s documented policy #2 is "publication date when no official numbering exists". Any future
re-sort of La Cultura would push *Inversiones* to the end.

Same class, lower risk: *Hyperion* and *La caída de Hyperion* both carry 1988-12-31 although *Fall* is 1990.
Most other dates use a "31 December of the previous year" convention (Dune = 1964-12-31 for a 1965 book), which
is harmless but worth knowing before trusting the column.

---

## 3. Halo verdict

The owner is right, and specifically right about Forerunner: one book misplaced, one missing.

**What is actually in the library** (30 Halo-universe books: 27 "Halo" + 3 "Halo - Forerunner"):

| Sub-series (official grouping) | In library | Correct? |
|---|---|---|
| Original Series + standalones | Fall of Reach, The Flood, First Strike, Ghosts of Onyx, Contact Harvest, Cole Protocol, Broken Circle, New Blood, Hunters in the Dark, Bad Blood, Legacy of Onyx, Envoy, Saint's Testimony, Rubicon Protocol, Epitaph, Empty Throne | yes, but on one flat scale |
| Forerunner Saga (Bear) | Cryptum, Primordio, **Dictámenes mortales** | **no** |
| Kilo-Five (Traviss) | *(nothing — Mortal Dictata is hiding in Forerunner)* | **no** |
| Master Chief (Denning) | Silent Storm, Oblivion, Shadows of Reach | content right, not grouped |
| Ferrets / Veta Lopis (Denning) | Last Light, Retribution, Divine Wind | content right, not grouped |
| Ace of Spades / Rion Forge (Gay) | Smoke and Shadow, Renegades, Point of Light | content right, not grouped |
| Anthologies | Evolutions, Fractures | content right, indexed 34 and 36 |

**Misplaced book, named:** `Dictámenes mortales` = *Halo: Mortal Dictata* (Karen Traviss, 2014). It belongs at
**Halo - Kilo-Five #3**, not Halo - Forerunner #3.

**Missing entry, named:** *Halo: Silentium* (Greg Bear, 2013) belongs at **Halo - Forerunner #3**.

**Also missing, and the owner did not mention these:**

- *Halo: Glasslands* (Traviss, 2011) — Kilo-Five #1
- *Halo: The Thursday War* (Traviss, 2012) — Kilo-Five #2
  → Kilo-Five is currently a trilogy with only its third volume, filed under the wrong name. This is why
  "Forerunner has 3 books" looked fine: the count was right, the shelf was wrong.
- *Halo: Shadow of Intent* (Staten, 2015 novella) — fills gap 12
- *Halo: Outcasts* (Denning, 2023) — sequel to *Oblivion*, main line
- *Halo: Edge of Dawn* (Gay, Dec 2025) — "A Master Chief Story", follows *Shadows of Reach*

Verdict: 3 of the 30 Halo rows are wrong (one misfiled, one anthology pair misnumbered), 2 are missing from a
trilogy the library already started, and the flat numbering cannot represent the structure. A split into
sub-series is the only fix that holds.

---

## 4. Proposed changes

Grouped by series. IDs are the `books.id` values from `/ingest/meta`, which is what `calibredb set_metadata`
wants. "—" means no change.

### Halo — main line (renumbered 1–16)

| id | Title | Current | Proposed |
|---|---|---|---|
| 103 | La caída de Reach | Halo 1 | Halo 1 |
| 96 | El Flood | Halo 2 | Halo 2 |
| 109 | Primer ataque | Halo 3 | Halo 3 |
| 107 | Los espectros de Onyx | Halo 4 | Halo 4 |
| 94 | Contacto Harvest | Halo 5 | Halo 5 |
| 97 | El Protocolo Cole | Halo 6 | Halo 6 |
| 98 | El círculo roto | Halo 7 | Halo 7 |
| 114 | Sangre nueva | Halo 8 | Halo 8 |
| 93 | Cazadores en la oscuridad | Halo 9 | Halo 9 |
| 116 | Testimonio de una santa | Halo 10 | Halo 10 |
| 101 | Enviado | Halo 13 | Halo 11 |
| 106 | Legado de Onyx | Halo 16 | Halo 12 |
| 108 | Mala sangre | Halo 23 | Halo 13 |
| 100 | El protocolo rubicón | Halo 30.5 | Halo 14 |
| 121 | Epitafio | Halo 32 | Halo 15 |
| 120 | Trono vacío | Halo 33 | Halo 16 |

Order: publication date, novellas included. *Envoy* is grouped by Halopedia under "Gray Team" with *The Cole
Protocol*; leaving it in the main line is defensible and avoids a two-book sub-series.

### Halo — sub-series

| id | Title | Current | Proposed |
|---|---|---|---|
| 92 | Halo: Cryptum | Forerunner 1 | Halo - Forerunner 1 |
| 110 | Primordio | Forerunner 2 | Halo - Forerunner 2 |
| 95 | Dictámenes mortales | Forerunner 3 | **Halo - Kilo-Five 3** |
| 105 | La última luz | Halo 11 | Halo - Ferrets 1 |
| 113 | Retribución | Halo 15 | Halo - Ferrets 2 |
| 122 | Viento divino | Halo 31 | Halo - Ferrets 3 |
| 104 | La tormenta silenciosa | Halo 24 | Halo - Master Chief 1 |
| 99 | El olvido | Halo 26 | Halo - Master Chief 2 |
| 115 | Sombras de Reach | Halo 29 | Halo - Master Chief 3 |
| 102 | Humo y sombras | Halo 16.5 | Halo - Ace of Spades 1 |
| 112 | Renegados | Halo 25 | Halo - Ace of Spades 2 |
| 111 | Punto de luz | Halo 30 | Halo - Ace of Spades 3 |
| 119 | Evoluciones | Halo 34 | Halo - Antologías 1 |
| 118 | Fracturas | Halo 36 | Halo - Antologías 2 |

Result: 7 series, every one with contiguous numbering, zero gaps.

If a 7-way split feels heavy, the minimum that fixes the actual errors is 3 series (Halo, Forerunner,
Kilo-Five) — but then every trilogy stays interleaved in the main line and the same ambiguity returns with
the next acquisition.

### Dune — pull the extras out of the novel scale

| id | Title | Current | Proposed |
|---|---|---|---|
| 76 | El camino hacia Dune | Dune 5.5 | Dune - Extras 1 |
| 79 | Tesoro en la arena | Dune 7.5 | Dune - Extras 2 |
| 62 | Las aguas de Kanly | Dune 8.5 | Dune - Extras 3 (comic) |
| 77 | Las arenas de Dune | Dune 8.6 | Dune - Extras 4 |

Books 1–8 stay as they are. Alternative: clear the series on all four and keep only the title. Either way, the
novel line should read 1–8 with no fractional slots.

### Other series

| id | Title | Current | Proposed | Why |
|---|---|---|---|---|
| 84 | Arianne | ASOIAF 5.5 | *(series cleared)* | Winds of Winter sample chapter, no ISBN |
| 23 | Los cantos de Hyperion | Hyperion 2.5 | *(series cleared)*, retitle "Los cantos de Hyperion (ómnibus)" | omnibus duplicating 1–2 |
| 75 | El Hobbit (ilustrado) | Legendarium 4 | Tierra Media 1 | numbering starts at 4 for no reason |
| 66 | El Señor de los Anillos | Legendarium 5 | Tierra Media 2 | idem |
| 3 | Espacio Revelación | *(none)* / idx 40 | Espacio Revelación 1 | Reynolds #1, orphan index |
| 37 | El ladrón cuántico | *(none)* / idx 1 | Jean le Flambeur 1 | Rajaniemi #1 |
| 40 | Visión ciega | *(none)* / idx 1 | *(leave)* | optional: Blindsight/Echopraxia duology |

Plus a one-off cleanup: clear `series_index` on ids 4, 9, 13, 31, 38, 39, 59, 63, 70, 81, 82, 117 (and 3, 37,
40 if not assigned above), since a NULL or empty series with a numeric index is always meaningless.

### Ordering rules I would keep

- Never renumber to fill a gap you cannot name. Gaps 14, 17–22, 27, 28, 35 in Halo stay unanswered above
  because the metadata does not prove what belongs there.
- For sub-series, publication order is correct in every case here (Ferrets, Master Chief, Ace of Spades,
  Forerunner, Kilo-Five all follow internal continuity in release order) — no invented chronology needed.

---

## 5. Books to acquire

### 5a. Missing from a series you collect

| Series | Book | Original title | Note |
|---|---|---|---|
| Halo - Forerunner | Silentium | *Halo: Silentium* (Bear, 2013) | completes the trilogy; the owner already flagged this |
| Halo - Kilo-Five | Glasslands | *Halo: Glasslands* (Traviss, 2011) | #1 |
| Halo - Kilo-Five | The Thursday War | *Halo: The Thursday War* (Traviss, 2012) | #2; Mortal Dictata already owned |
| Halo | Shadow of Intent | *Halo: Shadow of Intent* (Staten, 2015) | novella; also contained in *Fractures* |
| Halo | Outcasts | *Halo: Outcasts* (Denning, 2023) | sequel to *Oblivion* |
| Halo | Edge of Dawn | *Halo: Edge of Dawn* (Gay, 2025) | newest; Master Chief story |
| The Expanse | La caída del Leviatán | *Leviathan Falls* (2021) | **book 9, the finale.** ES edition verified: Penguin Random House, "La caída del Leviatán" |
| The Expanse | Memory's Legion | *Memory's Legion* (2022) | collects all eight novellas in one volume |
| La Cultura | Matter | *Matter* (Banks, 2004) | #8 |
| La Cultura | Surface Detail | *Surface Detail* (Banks, 2010) | #9 |
| La Cultura | The Hydrogen Sonata | *The Hydrogen Sonata* (Banks, 2012) | #10, last Culture novel |
| Odisea espacial | 3001: Odisea final | *3001: The Final Odyssey* (Clarke, 1997) | #4; series currently stops at 2061 |
| Dune | Prelude trilogy | *House Atreides / House Harkonnen / House Corrino* | ES verified: "Dune, la casa Atreides / Harkonnen / Corrino" (Debolsillo) |
| Dune | Caladan trilogy | *The Duke / The Lady / The Heir of Caladan* (2020–2023) | the most recent completed arc |
| Tierra Media | El Silmarillion | *The Silmarillion* (1977) | the missing 1–3 of the current "Legendarium 4–5" |
| Herederos del tiempo | Herederos del caos | *Children of Ruin* (2019) | ES verified title |
| Herederos del tiempo | Herederos del recuerdo | *Children of Memory* (2022) | ES verified title |

Deliberately excluded: Dune's Legends / Heroes / Schools trilogies (9 more volumes). They are prequels of
prequels and the library shows no sign of collecting that layer; add them only if the owner wants Dune to be a
completionist project.

### 5b. Suggested additions (fit the stated taste, not a gap)

| Author | Book | Why this one |
|---|---|---|
| Alastair Reynolds | *Redemption Ark* (El arca de la redención) | the library has *Revelation Space* #1 and *House of Suns* but none of the sequels — the biggest "you started this and stopped" hole in the collection |
| Alastair Reynolds | *Chasm City* (Ciudad abismo) | standalone in the same universe; readable without the trilogy |
| Hannu Rajaniemi | *The Fractal Prince* / *The Causal Angel* | *El ladrón cuántico* is there with no series and no sequels |
| Peter Watts | *Echopraxia* | pairs with *Visión ciega* |
| Isaac Asimov | *Fundación* / *Los propios dioses* | **zero Asimov in the library** despite being in the owner's stated taste |
| Ursula K. Le Guin | *La mano izquierda de la oscuridad* / *Terramar* | **zero Le Guin**, same reason |
| Cixin Liu | *La esfera de rayos* (*Ball Lightning*) | same author, same translator ecosystem, not a Three-Body book |
| Dan Simmons | *Ilium* / *Olympos* | the library has all of Hyperion and nothing else by Simmons |
| Charles Stross | *Glasshouse* | *Accelerando* is present; this is the other essential Stross standalone |

Note on Asimov/Le Guin: this is not a metadata defect, but a 115-book SF/F library with no Asimov and no Le Guin
while both appear in the owner's own list of favourite authors is worth saying out loud.

---

## 6. Open questions (do not guess these)

1. What does `Los cantos de Hyperion` (id 23) actually contain — books 1–2 or all four? Check the file before
   deciding whether to clear its series or flag it as an omnibus.
2. Is `Las aguas de Kanly` a `.cbz`? If so it belongs in a comics shelf, not Dune.
3. Halo gaps 14, 17–22, 27–28, 35: the original numbering source is unknown. Do not back-fill.
4. Whether the owner wants Halo split 7 ways or 3 ways. The change table assumes 7.
5. `Red God` (Red Rising #7) release status is unconfirmed — I did not verify it, so it is not in the list.
