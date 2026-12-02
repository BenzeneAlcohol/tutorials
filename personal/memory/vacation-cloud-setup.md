---
name: vacation-cloud-setup
description: From 2026-12-03 the user works away from this PC via claude.ai/code cloud sessions; what to sync back on return
metadata:
  node_type: memory
  type: project
  originSessionId: 7cdaae9c-7683-4729-be9e-46d1fdf71918
  modified: 2026-12-02T18:41:19.453Z
---

From 2026-12-03 the user is on vacation without this PC and works through cloud sessions at claude.ai/code on the private repo github.com/BenzeneAlcohol/tutorials. No timing experiments and no blog work while away. The blog is its own public repo, github.com/BenzeneAlcohol/blogs (the paper look is merged into `main`; commits use the GitHub noreply email, never the Gmail address).

Cloud sessions can't see `~/.claude/CLAUDE.md` or local memory, so `personal/` in the tutorials repo holds copies, imported by the project CLAUDE.md. Cloud sessions save new memories in `personal/memory/`.

**Why:** cloud sessions only see what is in the repo.
**How to apply:** when the user is back on this PC: pull and merge the cloud branches, copy new or changed files from `personal/memory/` into this memory folder, diff `personal/CLAUDE.md` against `~/.claude/CLAUDE.md`, then ask whether to keep the import section in CLAUDE.md (locally it loads the global rules twice).
