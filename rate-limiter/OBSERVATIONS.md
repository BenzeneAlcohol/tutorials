# Observations: rate limiting across multiple servers

Run on 2026-11-24. Limit: **10 requests per user per minute**, fixed window. Each run uses a new user name, so runs don't affect each other.

## Setup

| | |
|---|---|
| Servers | 1, 3 or 5 copies of [Server.java](src/main/java/demo/Server.java) (JDK `HttpServer`, 20 request threads each), ports 8081+ |
| Load balancer | [Client.java](src/main/java/demo/Client.java) sends request *i* to server *i mod N*, which is round robin |
| Shared store | Redis 7 in Docker (port 6380), Jedis 5.2 |
| Key | `ratelimit:<user>:<minute number>`, so a new minute gives a new key and a new count |

The three limiter modes ([Server.java](src/main/java/demo/Server.java)):
- **`memory`:** a `HashMap` inside each server.
- **`redis-naive`:** `GET` the count, add 1 in Java, `SETEX` it back.
- **`redis`:** `INCR`, which Redis performs as one atomic step, plus `EXPIRE` on the first request.

## Why use a rate limiter at all

- **Abuse:** scrapers, credential stuffing and client bugs stuck in a retry loop.
- **Fairness:** one customer shouldn't slow down everyone else.
- **Cost and protection:** it shields the database or a paid third-party API behind your endpoint.
- **Business rules:** free tier vs. paid tier limits.

Over the limit, the server answers **429 Too Many Requests** *without doing the work*.

## Results

| # | Servers | Mode | How requests were sent | Allowed (limit 10) | Runs |
|---|---|---|---|---|---|
| 1 | 1 | memory | one by one, 15 requests | **10** | 1 |
| 2 | 3 | memory | one by one, 30 requests | **30** | 1 |
| 3 | 5 | memory | one by one, 60 requests | **50** | 1 |
| 4 | 3 | redis-naive | one by one, 30 requests | **10** | 1 |
| 5 | 3 | redis-naive | all at once, 30 requests | **24, 25, 30** | 3 |
| 6 | 3 | redis (INCR) | all at once, 30 requests | **10, 10, 10** | 3 |
| 7 | 3 | redis, Redis stopped, first version | one by one | 0 allowed, **30 errors (500)** | 2 |
| 8 | 3 | redis, Redis stopped, `FAIL_OPEN = true` | one by one | **30** allowed | 1 |
| 9 | 3 | redis, Redis stopped, `FAIL_OPEN = false` | one by one | 0 allowed, **30 rejected (429)** | 1 |

What the client printed in run 2. Every server counted up to exactly 10, each on its own:
```
request 28 -> 200 allowed   server=8081  count=10/10
request 29 -> 200 allowed   server=8082  count=10/10
request 30 -> 200 allowed   server=8083  count=10/10
Allowed : 30   <-- the limit is 10 per minute
```

How many requests saw each count in a `redis-naive` "all at once" run. With a correct limiter, every count from 1 to 30 would appear exactly once:
```
      5 count=1      <- 5 requests all read "0" and all wrote "1"
      1 count=2
      1 count=3
      3 count=4
      8 count=5      <- 8 requests believed they were the 5th
      2 count=6
      3 count=7
      4 count=8
      2 count=9
      1 count=10     <- the stored count only reached 10, after 30 requests
```

## What the numbers show

1. **An in-memory limiter multiplies with the number of servers.** Each server keeps its own `HashMap` and sees only 1/N of the user's requests, so each one lets 10 through. The effective limit is `limit × servers`: 30 with 3 servers, 50 with 5. There's no error and no log line; every server is "working correctly".

2. **Autoscaling loosens the limit exactly when it matters.** Going from 3 to 5 servers raised the real limit from 30 to 50. Teams scale out during traffic spikes and attacks, which is when the limiter is most needed.

3. **It passes every test on one machine.** Run 1 (one server) is perfect. The bug only exists in a multi-server deployment, which is why it reaches production.

4. **Shared storage isn't enough; the update must be atomic.** `redis-naive` is correct when requests arrive one by one (run 4: exactly 10). When they arrive together (run 5), several requests `GET` the same value before any of them writes back. Five requests all read 0 and all wrote 1. The limiter let through 24–30 of 30 requests. The final stored count was 10, so even looking at Redis afterwards hides how many got through.

5. **`INCR` fixes it because Redis does the read, add and write as one step.** Redis runs commands one at a time, so no two requests can receive the same number. Run 6 gave exactly 10 in all three runs, with 30 requests arriving at once across 3 servers.

6. **The fail-open code was written but never ran (run 7).** The first version called `redis.getResource()` *above* the `try` block. When Redis was down, connecting threw the exception there, the `catch` never ran, and every request became a 500. The intended "let requests through" fallback did nothing. The fix was moving one line inside the `try`. Test your fallback paths by actually stopping the dependency.

7. **When Redis is down, you have to choose (runs 8 and 9).**
   - **Fail open:** 30 of 30 allowed. The API stays up, but nobody is limited until Redis is back.
   - **Fail closed:** 30 of 30 rejected. The API is protected, but it's down for everyone, so a Redis outage becomes an API outage.

## Production tradeoffs

| Topic | What to know |
|---|---|
| **Where the counter lives** | Memory works only with one instance. Any shared counter (Redis, or the gateway's own store) must be updated atomically: `INCR`, a Lua script, or `MULTI`/`EXEC`. |
| **Redis on every request** | It adds a network round trip (sub-millisecond on a local network) to every request. If Redis is slow, every request is slow, so give the Redis client a **short timeout**. The Jedis default is 2 s, which would add up to 2 s to every request while Redis is unreachable. |
| **Fail open vs. closed** | Most teams fail open on normal endpoints, so the limiter can't take the site down, and fail closed on sensitive ones (login, password reset, payments), where an attacker could wait for an outage. Alert when the fallback is being used. |
| **Expiry** | Always give counter keys a TTL. In this demo the key includes the minute number, so a missing TTL only wastes memory. With a single key per user (`ratelimit:alice`), a crash between `INCR` and `EXPIRE` leaves a key that never expires, and the user is blocked forever. Combine the two in one step (Lua or `MULTI`) in that design. |
| **Fixed window burst** | A caller can send 10 requests at 12:03:59 and 10 more at 12:04:00: **2× the limit within 1 second**. If that matters, use a sliding window counter or a token bucket. |
| **Gateway limiters have the same problem** | nginx `limit_req` counts per nginx instance, so two load balancers mean double the limit. Managed gateways (AWS API Gateway, Cloudflare, Envoy with a global rate limit service) share the count for you. |
| **Choosing the key** | Per user or API key is better than per IP. Many users can share one IP (offices, mobile carriers), and one attacker can use many. |
| **Tell clients** | Return `Retry-After` and `X-RateLimit-Remaining` headers, so well-behaved clients back off instead of retrying immediately. |
| **Monitor** | Track the 429 rate per key and the count of fail-open events. A sudden jump in 429s means an attack, or a client stuck in a retry loop. |

## Takeaway

A rate limiter is only as good as its counter. With more than one server, the counter must be **shared** (one place every server asks), updated **atomically** (one `INCR`, never read-then-write), and you must decide **what happens when the shared store is down**.

## Caveats

- The "load balancer" is the client sending to ports in turn. A real round-robin load balancer behaves the same way for this purpose. Sticky sessions or IP hashing would hide problem 1 until a server is added or removed.
- The race in run 5 depends on timing, so the count varied between runs (24–30). It never showed fewer than 24.
- Redis was stopped completely (connection refused, which fails fast). A Redis that is *slow* or hanging is worse: each request waits for the client timeout. Not tested here.

## Open questions

- Sliding window counter or token bucket in Redis (a Lua script): how much code does it add, and does it fix the boundary burst?
- What does a 2-second Redis hang do to response times with the default Jedis timeout?

## Commands to reproduce

```bash
docker compose up -d
run() { mvn -q exec:java -Dexec.mainClass=demo.Client -Dexec.args="$1"; }
./servers.sh start 1 memory      && run "1 15 one-by-one"
./servers.sh start 3 memory      && run "3 30 one-by-one"
./servers.sh start 5 memory      && run "5 60 one-by-one"
./servers.sh start 3 redis-naive && run "3 30 one-by-one"
./servers.sh start 3 redis-naive && run "3 30 together"
./servers.sh start 3 redis       && run "3 30 together"
./servers.sh start 3 redis && docker compose stop redis && run "3 30 one-by-one"; docker compose start redis
# for fail closed: set FAIL_OPEN = false in Server.java, then repeat the line above
./servers.sh stop
```
