# 37. The client address behind a reverse proxy, and a database the server does not administer

Date: 2026-12-25

## Status

Accepted

## Context

The server is deployed behind a TLS-terminating reverse proxy (CLAUDE.md: TLS only), typically
in an OCI container and often against a PostgreSQL the operator already runs. Two things in the
server assumed otherwise.

**The client address.** The `/api/v1/auth/*` routes are rate-limited per client address
(ADR 0029), keyed on the TCP peer. Behind a proxy every request's peer is the proxy, so all users
share one bucket: twenty failed sign-ins a minute by anyone lock everyone out. The real client
address is in `X-Forwarded-For`, but that header is whatever the sender wrote. Believing it from
anyone lets an attacker rotate it per request and escape the limit entirely, which is worse than
the shared bucket.

Ktor's `XForwardedHeaders` plugin rewrites `origin` from the header for every request, whoever
the peer is, and by default takes the first (leftmost, client-written) entry. Its
`skipKnownProxies` matches exact strings, not ranges, and still applies to requests from
untrusted peers. Restricting it to an allowlist would mean reimplementing the part that matters.

**The PostGIS extension.** The first migration runs `CREATE EXTENSION IF NOT EXISTS postgis`. In
the Compose stack the database login is the container's superuser, so that works. An operator's
PostgreSQL gives an application an ordinary login that owns its database, and PostGIS is not a
trusted extension: only a superuser can create it. The migration then fails with Flyway's
wrapping of `permission denied to create extension "postgis"`, several screens of stack trace
from which an operator has to dig out the actual instruction.

## Decision

### An allowlist of trusted proxies

`TRAILOG_TRUSTED_PROXIES` is a comma-separated list of IPv4 and IPv6 addresses and CIDR ranges.

- **Empty, the default, trusts nothing.** The client address is the peer's and the header is
  never read. An upgrade changes nothing until the operator opts in.
- **The header is believed only from a trusted peer.** A request from any other peer is keyed on
  that peer, whatever it sends.
- **It is read from the right.** Each proxy appends the address it received the request from,
  so the rightmost entries are the ones written by proxies we trust, and everything to their left
  may have been written by the client. The server skips entries that are themselves trusted
  proxies and takes the first that is not. If all of them are trusted, the leftmost is the
  client. The walk reads at most 32 entries, so padding the header cannot push the answer
  anywhere.
- **A malformed header falls back to the peer.** An entry that is not an IP literal, met before
  an untrusted address is found, means a trusted proxy did not write what we expect; the safe
  answer is the proxy's own address, which is the pre-change behaviour. Garbage left of the
  client's entry is never reached.
- **Literals only, no DNS.** Entries are parsed as IPv4 dotted quads or IPv6 literals, never
  through a resolver: a header value must not become a DNS query, and a configured host name
  would make trust depend on DNS. IPv4-mapped IPv6 addresses count as their IPv4 address, so one
  client is one key however a socket reports it.
- **Strict configuration.** A host name, a malformed entry, a range with host bits set or a `/0`
  range is a startup error naming the entry. `/0` would let every client set its own address,
  and a typo should not silently widen or narrow trust.

The resolver is a pure function (`resolveClientAddress`), unit-tested on its own, and the rate
limiter's key is the only consumer. The server reads no other forwarded header: every URL it
builds comes from `TRAILOG_PUBLIC_URL`, so `X-Forwarded-Proto` and `X-Forwarded-Host` are
irrelevant and ignored. The address is not logged.

### PostGIS is created by the operator

The server does not require a superuser login and does not try to work around the missing
privilege. The operator creates the extension once, as a superuser, before the first start;
`CREATE EXTENSION IF NOT EXISTS` in V1 is then a no-op for the owning login (a test proves it).
No other migration needs more than database ownership.

Before migrating, the server checks that PostGIS is installed in the database, or available and
creatable by the current login. If not, it stops with a message saying exactly what a superuser
must run, or that the PostGIS package is not installed, instead of Flyway's error. A superuser
login, as in the Compose stack, passes the check and V1 creates the extension as before.

## Consequences

- Behind a proxy, sign-in rate limiting works per client once the operator sets the allowlist.
  Without it, it works as before: per peer, which behind a proxy is global. The deployment guide
  says so prominently.
- An allowlist that includes client addresses lets those clients choose their key. The guide
  asks for the narrowest list.
- IPv6 clients are keyed per address, not per /64. A client with a whole prefix can rotate
  addresses within it. This is unchanged from before and accepted for now; the per-username
  backoff in the database still limits password guessing.
- Operators of a shared PostgreSQL need no superuser credentials in the application, which is
  what they expect. PostGIS upgrades (`ALTER EXTENSION postgis UPDATE`) remain the operator's.
- Dumps taken as the owning login are restored with the extension excluded, since the owner
  cannot recreate it; `docs/deployment.md` documents both forms.
