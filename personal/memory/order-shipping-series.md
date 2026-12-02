---
name: order-shipping-series
description: "Decisions for the pg-queue replacement: a four-phase order-to-warehouse shipping series, with Kafka kept separate"
metadata:
  node_type: memory
  type: project
  originSessionId: cc1303ad-8622-4dd5-a664-5da9ca73109a
  modified: 2026-11-30T15:04:19.984Z
---

On 2026-11-30 the user chose to replace `pg-queue` with a four-phase series about shipping paid orders through an external warehouse. Each paid order must eventually create exactly one shipment.

Decided by the user:
- Four phases, so each part can go deep: (1) one server, (2) three servers sharing Postgres, (3) bad jobs, (4) Kafka on its own. The user approved this high-level design on 2026-11-30.
- The concept is "effectively once": how to make something happen exactly once across separate systems when any of them can fail and you can't always tell whether it happened. Queues, leases and Kafka are the tools, not the topic. Leave out experiments that don't serve this concept.
- Phase 2, test 4 is now: freeze a worker during the warehouse call, and compare holding a row lock with using a lease. The FOR UPDATE vs SKIP LOCKED speed test was saved for a separate post.
- Phase 1's low-level design was approved on 2026-11-30. `shipping-1-monolith` has since been built, tested and reviewed twice, with the fixes made. No blog post has been written yet. The agreed designs are in `shipping-design.md` in the tutorials folder. Stop before phase 2 and agree its low-level design first.
- Detecting duplicate shipments is "the whole point" for the user. Our `shipments` table must be able to hold several shipments per order, and the checker must find duplicates from the warehouse's own records. A pass only counts if the repeated request really happened.
- Accepted defaults: tutorial, not a real system; small load; plain Java with no frameworks; the warehouse accepts an idempotency key and returns the original result; no cancellations or address changes; Kafka as the broker; leave `pg-queue` as it is until the replacements work.
- Don't write the blog posts yet. Agree the high-level design first, then the low-level design. No code until the user says go.

**Why:** the user found `pg-queue` and its OBSERVATIONS.md unsatisfying. They wanted a realistic production problem that starts as a monolith and becomes distributed.

**How to apply:** check which design step was last agreed before continuing. Ask the user for the opening story before writing the first post, and don't invent one. Follow [[blog-writing-style]] when writing starts.
