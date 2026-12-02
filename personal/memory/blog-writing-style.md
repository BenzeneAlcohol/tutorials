---
name: blog-writing-style
description: "How the user wants blog post prose written (human, narrative, not punchy AI style)"
metadata:
  node_type: memory
  type: feedback
  originSessionId: c99d7de3-22b8-429d-81f8-537aaba2f921
  modified: 2026-11-26T12:40:41.873Z
---

Write blog post prose (the AstroPaper blog in `blog/`) in a human, narrative voice: longer connected sentences, first person where natural ("I wrote a small program that..."), and for each experiment explain how it was implemented and why before moving on to what was observed.

Avoid the "every line is a revelation" style: strings of short punchy sentences, bold lead-ins on every bullet or paragraph, and dramatic one-line conclusions. Plain paragraphs beat bullet lists of bolded facts. Not every sentence has to be catchy.

**Why:** On 2026-11-26 the user said a PgBouncer section I wrote "became very AI written" after the first paragraphs. Earlier they had also found the stale-cache post too dense with bold (68 bold phrases). Their own intro to the pooling post is the reference for the voice they like.

**How to apply:** For any new post or section, structure it as setup/implementation → why it was built that way → results → explanation, in flowing paragraphs. Keep bold rare. Summary boxes and reference tables can stay as lists or tables.

When correcting the user's existing posts, change as little as possible: fix only the wrong sentence and keep their wording around it. If the repo code can't reproduce a result, state that limitation rather than adding code, unless they ask for a rerun. (On 2026-11-30 they asked for minimal changes, limitation notes for now, and less bold in the four reference posts.)

In any walkthrough or technical post, explain the running system before showing code: every process and what it stands for, its port, every endpoint and who calls it (including test-only ones), where each part keeps its data, and what's real or simulated. Introduce each part before showing code that uses it, and say which process each piece of code runs in. **Why:** on 2026-12-01 the user said that from my phase 1 code walkthrough they "wouldn't even know there was another warehouse endpoint". The file list did call the warehouse a separate process, but never gave its port or endpoints. **How to apply:** assume the reader has never opened the code. `shipping-1-monolith/WALKTHROUGH.md` was written to follow this.
