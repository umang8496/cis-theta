<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD036 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# H21. Capstone: "type a URL and press Enter"

## Contents

| #     | Sub-topic                                                                        | Tag  |
| ----- | -------------------------------------------------------------------------------- | ---- |
| 21.01 | The full trace: from keystroke to rendered bytes                                 | CORE |
| 21.02 | The same trace through a failure at every layer                                  | CORE |
| 21.03 | Design scenario: TLS and HTTP architecture for a multi-region public API         | DEEP |
| 21.04 | Interview question bank, grouped by layer                                        | CORE |
| 21.05 | The story: the certificate that expired on the inside                            | CORE |
| 21.06 | Labs: a narrated trace in Java, Chromium's view, a failure matrix, mTLS and ACME | CORE |
| 21.07 | Exercises                                                                        |      |
| 21.08 | Solutions                                                                        |      |
| 21.09 | Takeaways                                                                        |      |

Tags: **CORE** is what an architect is expected to explain unprompted, **DEEP** is the mechanism underneath it, **AWARE** is a fact to know exists and not to derive.

Terms used throughout.  
Each is defined here, before any section uses it.  
Terms from H01 to H20 (URL, origin, DNS, resolver, TCP handshake, TLS 1.3 handshake, SNI, ALPN, certificate chain, trust store, HTTP/1.1, HTTP/2, QUIC, HTTP/3, Alt-Svc, HSTS, edge, origin server, RTT) keep their meaning.  
The ones this module leans on hardest are restated briefly.

- **Layer**: one protocol in the stack a request passes through, each with its own job and its own failures: URL handling in the browser, DNS, TCP (or QUIC over UDP), TLS, HTTP, and the server side behind the edge.
- **Trace**: an ordered record of every step one request took, with a timestamp per step. A **narrated trace** also says, at each step, what was decided and why.
- **HSTS** (HTTP Strict Transport Security, H16): a response header, `Strict-Transport-Security`, that tells a browser to use only https for this host for a stated time. The **preload list** is a list of such hosts compiled into the browser, so that even the first visit never uses plain http.
- **HTTPS record** (RFC 9460, H19): a DNS record type (number 65) that tells a client, before it connects, which application protocols the service offers (its `alpn` parameter, for example `h3,h2`), and optionally address hints and a different port. **SVCB** is the general form; HTTPS is SVCB for https.
- **NXDOMAIN**: the DNS answer "this name does not exist" (response code 3). **NODATA**: the name exists but has no record of the type asked for (response code 0 with an empty answer). They are different answers, and clients treat them differently.
- **RST**: a TCP segment with the reset flag. A host sends one in reply to a SYN when nothing listens on the port: the connection is **refused** at once. A **dropped SYN** gets no reply at all, so the client retries and eventually times out.
- **TLS alert**: a short TLS message that reports an error, with a level (warning or fatal) and a code: for example `protocol_version` (70), `certificate_expired` (45), `internal_error` (80), `certificate_required` (116). A fatal alert ends the connection. Whichever side detects the problem sends it.
- **PKIX validation**: the certificate checks a TLS client makes (H13): the chain ends at a root in its trust store, every signature verifies, every certificate is within its dates, and the requested host name matches a subjectAltName of the leaf.
- **Reverse proxy**: a server that accepts requests on behalf of other servers and forwards them. The servers behind it are its **upstreams** (here, the **backends**). A **load balancer** is a reverse proxy, or a network device, that spreads requests over several upstreams. In this module the **edge** is the reverse proxy that faces the internet and terminates the users' TLS.
- **mTLS** (mutual TLS): a TLS handshake in which the client also presents a certificate and proves it holds the key, so that the server knows which client it is talking to. Here the edge is the client and each backend checks the edge's certificate against an **internal CA**, a certificate authority that only the company's own servers trust.
- **ACME** (Automatic Certificate Management Environment, RFC 8555, H16): the protocol a server uses to obtain a certificate from a CA without a human. The server proves it controls the name by answering a **challenge**: serving a token over HTTP on port 80 (**http-01**), publishing it in DNS (**dns-01**), or presenting a special certificate on port 443 (**tls-alpn-01**).
- **502, 503, 504**: the HTTP status codes a proxy sends when the problem is behind it. **502 Bad Gateway**: the upstream could not be reached or sent something invalid. **503 Service Unavailable**: no upstream is available or the service is shedding load. **504 Gateway Timeout**: the upstream did not answer in time. The semantics belong to the RESTful APIs track (R4); here they are failure signatures.
- **Request ID**: a unique value an edge attaches to each request (here the `X-Request-Id` header) and every server logs, so that one request can be followed through all the logs.
- **Failure signature**: the combination of what each party sees for one kind of failure: the browser's error, the client library's exception, the server log line, and the packets on the wire. Recognising signatures is how a failure is located to a layer quickly.

Outputs in this module are real.  
They come from `Trace.java` (about 230 lines of plain JDK 21: a narrated HTTPS client with its own DNS lookups, and a stub DNS server),  
a Rust backend and a Rust TLS probe on `rustls` 0.23 and `hyper` 1, Caddy 2.6.2 as the edge and as a private ACME CA, OpenSSL 3.0.13 (`s_server` for an expired certificate),  
curl 8.5.0, tshark 4.2, and Chromium 158 driven by Playwright with its own trust store.  

Everything runs on one Linux machine over the loopback interface, so round-trip times are near zero and the timings show the work each party does, not network distance (H20 covered distance).  
Facts not observed in the labs are marked "from memory".

---

## 21.01 The full trace: from keystroke to rendered bytes

The browser parses the typed text into a URL, normalises the host name, and checks HSTS, which can rewrite http to https before any packet leaves.  
It asks DNS for the host's HTTPS record (which can announce HTTP/3) and its addresses.  
It opens a TCP connection (or a QUIC connection over UDP), runs a TLS 1.3 handshake that carries SNI and ALPN, validates the server's certificate chain, name and dates, and sends the HTTP request inside TLS.  
At the server side the request reaches an edge that terminated TLS, which picks a backend, opens or reuses its own TLS connection to it (often mutual TLS and HTTP/2), and forwards the request with added headers.  
The response travels back the same way, the browser renders it and fetches what it references, and the connections stay open for the next request.  
Every one of these steps can be seen and timed; the labs below do exactly that. **[CORE]**

### The stack in the labs

| Name                 | What it is                                                                                             | Address                        | Module |
| -------------------- | ------------------------------------------------------------------------------------------------------ | ------------------------------ | ------ |
| Stub DNS server      | `Trace.java dns`: authoritative for `shop.test`, answers A, AAAA and HTTPS, NXDOMAIN for unknown names | 127.0.0.54:53 (UDP)            | H03    |
| Edge                 | Caddy: TLS 1.3 for users, HTTP/1.1, HTTP/2 and HTTP/3, HSTS, round-robin load balancing                | 127.0.0.1:8443 (TCP and UDP)   | H16    |
| backend-1, backend-2 | Rust, `rustls` and `hyper`: TLS 1.3 only, client certificate from the internal CA required, h2 or h1   | 127.0.0.1:9001, 127.0.0.1:9002 | H17    |
| Clients              | `Trace.java` (narrated), the Rust `probe`, curl, Chromium                                              | n/a                            | n/a    |

The names are resolved by the lab's own DNS server (for `Trace.java`) or by mapping rules (for Chromium and curl),  
and the certificates come from two lab CAs: "H21 Public Root CA", which plays the part of a public CA that browsers trust, and "H21 Internal mTLS CA", which only the edge and backends trust.  
The clients trust the public one through their trust store, with no verification turned off anywhere.

### The sequence

```mermaid
sequenceDiagram
    autonumber
    participant B as Browser
    participant D as DNS resolver
    participant E as Edge (Caddy)
    participant K as Backend
    Note over B: parse URL, IDNA, HSTS rewrite to https
    B->>D: HTTPS record for _8443._https.www.shop.test
    D-->>B: alpn h3,h2 and ipv4hint
    B->>D: A and AAAA for www.shop.test
    D-->>B: 127.0.0.1 and NODATA
    B->>E: TCP SYN
    E-->>B: SYN-ACK
    B->>E: ClientHello with SNI and ALPN
    E-->>B: ServerHello, certificate, Finished
    Note over B: validate chain, dates and name
    B->>E: GET /search inside TLS
    E->>K: TCP and TLS 1.3 with client certificate CN=edge
    E->>K: GET /search over HTTP/2 with X-Request-Id
    K-->>E: 200 and hello from backend-2
    E-->>B: 200 with HSTS and Alt-Svc headers
    B->>E: next request on the same connection
```

### 01. The URL: parsing and normalising

The typed text is `http://WWW.Shop.test:8443/search?q=caf%C3%A9#top`.  
The browser first decides whether it is a URL at all or a search term (from memory: the address bar treats text with no scheme and no dot as a search).  
Then it splits the URL into parts (H07):

- **Scheme** `http`: which protocol, and the default port if none is given (80 for http, 443 for https).
- **Host** `WWW.Shop.test`: lowercased, because DNS names compare without case, and converted to ASCII by IDNA if it contains non-ASCII letters (a name like `café.test` becomes `xn--caf-dma.test`, H01).
- **Port** `8443`.
- **Request target** `/search?q=caf%C3%A9`: the path and query, sent as they are. `%C3%A9` is the percent-encoded UTF-8 of "é" (H01).
- **Fragment** `#top`: used by the browser to scroll within the page, and never sent to the server.

`Trace.java` does the same with `java.net.URI` and `IDN.toASCII`:

```text
   27.9 ms  URL    scheme http, host www.shop.test, port 8443, request target /search?q=caf%C3%A9, fragment #top (stays in the browser, never sent)
```

### 02. HSTS: the rewrite that happens before any packet

The browser looks the host up in its HSTS state: the preload list it ships with, plus hosts that earlier sent a `Strict-Transport-Security` header.  
A match on the host, or on a parent domain whose entry has `includeSubDomains`, means the http URL is rewritten to https locally, with no request on the network (H16).  
`Trace.java` carries a one-entry preload list (`shop.test`, with subdomains):

```text
   43.3 ms  HSTS   preloaded entry for shop.test (includeSubDomains): rewrite to https://www.shop.test:8443/search?q=caf%C3%A9 before any packet is sent
```

Chromium shows the same thing as a redirect it made up itself.  
After three visits that received the edge's HSTS header, a typed `http://` URL was answered by a `307` that never touched the network, marked with the reason `HSTS` (Lab 02):

```text
typed http://, visit 4     200 over h2: hello from backend-1   redirects: http://www.shop.test:8443/ -> 307 HSTS
```

Without HSTS the first request would go out as plain http, and anyone on the path could answer it with a redirect to a look-alike site (the SSL-stripping attack, H16).  
That first request is the gap the preload list closes.

### 03. DNS: the HTTPS record, then the addresses

The client needs two things from DNS: where to connect, and how. It asks for the HTTPS record and for A and AAAA records (H03, H19).  
Because this edge listens on 8443 rather than 443, the HTTPS record lives under a port-prefixed name, `_8443._https.www.shop.test` (RFC 9460 section 2.3, from memory);  
for port 443 it would be the host name itself.

```text
   69.7 ms  DNS    HTTPS _8443._https.www.shop.test -> priority 1, target ".", alpn=h3,h2, ipv4hint=127.0.0.1, TTL 300
   86.1 ms  DNS    A www.shop.test -> 127.0.0.1, TTL 300
   87.9 ms  DNS    AAAA www.shop.test -> no AAAA record (NODATA)
```

The HTTPS record says three things: priority 1 (a service record, not an alias), target `.` (the same name), and `alpn=h3,h2`, so a browser that supports HTTP/3 may try QUIC on the first connection instead of waiting to learn about it from an `Alt-Svc` header on a TCP response (H19).  
The `AAAA` answer is NODATA: the name exists, it has no IPv6 address, so the client uses IPv4. The DNS server saw the three questions:

```text
dns: HTTPS _8443._https.www.shop.test. -> NOERROR, 1 answer(s)
dns: A www.shop.test. -> NOERROR, 1 answer(s)
dns: AAAA www.shop.test. -> NOERROR, 0 answer(s)
```

`Trace.java` asks one question at a time to keep the narration simple.  
A browser sends them in parallel and, with both A and AAAA answers, races IPv6 and IPv4 connections (Happy Eyeballs, H03).  
In a real deployment the questions go to a recursive resolver, which answers from its cache or walks from the root to the authoritative server;  
here the stub server is the authoritative server and there is no cache.  
The TTL of 300 seconds is how long a resolver and the browser may reuse each answer.

### 04. TCP (or QUIC)

With an address, the client opens a TCP connection: SYN, SYN-ACK, ACK, one round trip (H04).  
Every lab client and server sets `TCP_NODELAY`, so small writes are not held back by Nagle's algorithm (H04).

```text
   92.4 ms  TCP    connected /127.0.0.1:50328 -> /127.0.0.1:8443 (SYN, SYN-ACK, ACK)
```

A browser that chose HTTP/3 (from the HTTPS record or an earlier `Alt-Svc`) sends a QUIC Initial packet over UDP instead, and the QUIC handshake carries the TLS 1.3 handshake inside it,  
so transport and encryption are set up in the same round trip (H18). Lab 02 shows Chromium using HTTP/3 against this edge.

### 05. TLS 1.3: ClientHello, SNI, ALPN, and the handshake

The client sends a ClientHello with the TLS versions it supports, its key share, the host name in SNI (so the edge knows which certificate to present) and the application protocols it speaks in ALPN (H15).  
`Trace.java` offers only `http/1.1`; a browser offers `h2` and `http/1.1`.

```text
  209.7 ms  TLS    ClientHello: TLSv1.3, SNI www.shop.test, ALPN [http/1.1]
  339.2 ms  TLS    handshake done: TLSv1.3, TLS_AES_128_GCM_SHA256, ALPN chose http/1.1
```

The edge answered with ServerHello, its certificate and Finished in one flight, and chose `http/1.1` because that was all the client offered.  
The 130 ms between the two lines is the JVM loading and warming its TLS code for the first handshake in a fresh process (H20 measured the same).  
The packet capture shows how little of it was the server: the ServerHello left the edge 0.9 ms after the ClientHello arrived.

```text
    37.5 ms  50328 -> 8443  TCP     50328 → 8443 [SYN] Seq=0 Win=65495 Len=0 MSS=65495 SACK_PERM TSval=1079035993 TSecr=0 WS=1024
    37.5 ms   8443 -> 50328 TCP     8443 → 50328 [SYN, ACK] Seq=0 Ack=1 Win=65483 Len=0 MSS=65495 SACK_PERM TSval=2692519060 TSec
   214.7 ms  50328 -> 8443  TLSv1.2 Client Hello (SNI=www.shop.test)
   215.6 ms   8443 -> 50328 TLSv1.3 Server Hello, Change Cipher Spec, Application Data, Application Data, Application Data, Applica
```

The protocol column says `TLSv1.2` for the ClientHello because tshark shows the record layer's version field, which TLS 1.3 freezes at an old value for compatibility with middleboxes;  
the real version is negotiated in the `supported_versions` extension (H15).  
The ServerHello is labelled `TLSv1.3` because tshark reads that extension in it.

### 06. Certificate validation

The client validates what the edge sent (H13): the leaf's issuer is in the client's trust store, the signature verifies, today is within the certificate's dates, and `www.shop.test` matches a subjectAltName.  
`Trace.java` sets `setEndpointIdentificationAlgorithm("HTTPS")`, without which JSSE checks the chain but not the name.

```text
  341.6 ms  CERT   CN=www.shop.test, issued by CN=H21 Public Root CA, valid until 2027-01-09T14:54:31Z
  341.9 ms  CERT   chain verified to a trusted root (PKIX), dates checked, name www.shop.test matched a subjectAltName
```

A browser does more than this (from memory): it checks revocation in its own way (Chromium uses its CRLSet list rather than live OCSP queries),  
requires Certificate Transparency proof for publicly trusted certificates, and applies its own root program's rules.  
For a private root installed locally, as in Lab 02, Certificate Transparency is not required.

### 07. The HTTP request, inside TLS

The request is ordinary HTTP/1.1 text, encrypted into TLS application-data records (H07, H14):

```text
  348.0 ms  HTTP   GET /search?q=caf%C3%A9 HTTP/1.1, 99 bytes, encrypted in TLS records
```

### 08. The server path: edge, load balancer, backend

The edge decrypted the request and passed it to its reverse proxy, which picked a backend by round robin.  
The backend is reached over a separate connection with its own TLS handshake: the edge is now the client, presents its own certificate `CN=edge` from the internal CA, sends SNI `backend.internal`,  
and speaks HTTP/2 to the backend whatever the user's connection used.  
The capture shows the edge opening that connection only when the first request arrived, and the second backend's connection only when the second request was sent to it:

```text
   288.8 ms  36126 -> 9002  TCP     36126 → 9002 [SYN] Seq=0 Win=65495 Len=0 MSS=65495 SACK_PERM TSval=195165842 TSecr=0 WS=1024
   288.8 ms   9002 -> 36126 TCP     9002 → 36126 [SYN, ACK] Seq=0 Ack=1 Win=65483 Len=0 MSS=65495 SACK_PERM TSval=2751934212 TSec
   289.0 ms  36126 -> 9002  TLSv1   Client Hello (SNI=backend.internal)
   289.3 ms   9002 -> 36126 TLSv1.3 Server Hello, Change Cipher Spec, Application Data
   312.7 ms  42420 -> 9001  TCP     42420 → 9001 [SYN] Seq=0 Win=65495 Len=0 MSS=65495 SACK_PERM TSval=171850382 TSecr=0 WS=1024
   312.7 ms   9001 -> 42420 TCP     9001 → 42420 [SYN, ACK] Seq=0 Ack=1 Win=65483 Len=0 MSS=65495 SACK_PERM TSval=462536341 TSecr
   313.1 ms  42420 -> 9001  TLSv1   Client Hello (SNI=backend.internal)
   318.9 ms   9001 -> 42420 TLSv1.3 Server Hello, Change Cipher Spec, Application Data
```

The edge also rewrote the request on the way through: it added `X-Forwarded-For` (the user's address, which the backend would otherwise never see because the TCP connection now comes from the edge) and `X-Request-Id`, a fresh UUID per request.  
Each backend logged what it received:

```text
backend-1: GET /search HTTP/2.0 from TLS client CN=edge, x-forwarded-for=127.0.0.1, x-request-id=6931601b-6ee8-4340-a9a3-c0910f304f4a
backend-2: GET /search HTTP/2.0 from TLS client CN=edge, x-forwarded-for=127.0.0.1, x-request-id=a3836c96-56b7-47ad-ba0c-1c7f99c81186
```

Three facts are visible here and nowhere on the user's side: the request reached the backend as HTTP/2 although the user spoke HTTP/1.1,  
the backend knows the caller as `CN=edge` from the client certificate, and each request carries its own ID.  
The edge's access log records the user-facing side of the same requests, including the SNI and the time the edge spent, which for the first request includes opening the connection to the backend:

```text
15:09:32.883  HTTP/1.1  TLS 1.3  SNI www.shop.test  www.shop.test:8443/search?q=caf%C3%A9  200  3.2 ms
15:09:32.912  HTTP/1.1  TLS 1.3  SNI www.shop.test  www.shop.test:8443/search?q=caf%C3%A9  200  8.5 ms
```

### 09. The response

The response came back through the edge with headers the edge added:

```text
  364.9 ms  HTTP   HTTP/1.1 200 OK, 21 body bytes: hello from backend-2
  365.6 ms           server: Caddy
  365.7 ms           x-backend: backend-2
  365.8 ms           x-backend-saw: HTTP/2.0 from CN=edge
  366.0 ms           alt-svc: h3=":8443"; ma=2592000
  366.2 ms           strict-transport-security: max-age=31536000; includeSubDomains
```

`x-backend` and `x-backend-saw` are the lab backend's own headers. `alt-svc: h3=":8443"` tells the browser that HTTP/3 is available on UDP port 8443 for the next 30 days (H19).  
`strict-transport-security` is the HSTS policy that made the 307 in step 02 possible on later visits.

### 10. Connection reuse

The second request used the same TCP connection and the same TLS session: no DNS, no handshake, one round trip (H20).  
The edge sent it to the other backend, because load balancing is per request, not per connection:

```text
  367.4 ms  HTTP   same connection, no new handshake: GET /search?q=caf%C3%A9 HTTP/1.1, 99 bytes, encrypted in TLS records
  376.8 ms  HTTP   HTTP/1.1 200 OK, 21 body bytes: hello from backend-1
  379.7 ms  TCP    done: close_notify sent, socket closed
```

`close_notify` is the TLS alert that says "I am closing on purpose", which lets the other side tell a deliberate end from a truncated stream (H14).

### 11. Rendering and what comes next

A browser does not stop at the first response (from memory, standard browser behaviour).  
It parses the HTML as it streams in, discovers stylesheets, scripts and images, and requests them, over the same HTTP/2 or HTTP/3 connection as parallel streams (H17, H19)  
when they come from the same origin, or over new connections to other origins, each repeating steps 03 to 06.  

Rendering waits for the CSS it needs and for scripts that block parsing.  
The bytes reach the screen after layout and paint.  
These are front-end topics outside this track; what belongs here is that every additional origin costs its own DNS, TCP and TLS work unless it is coalesced onto an existing connection  
(H17: an HTTP/2 connection can be reused for another host name that its certificate also covers, here `api.shop.test`, if it resolves to the same address).

### 12. The same trace in a browser, over HTTP/3

Chromium in Lab 02 used HTTP/3 when told to use QUIC for this origin, and stayed on HTTP/2 when left to discover HTTP/3 from the `Alt-Svc` header:

```text
-- --origin-to-force-quic-on=www.shop.test:8443
visit 1                    200 over h3: hello from backend-2
visit 2                    200 over h3: hello from backend-1
-- no flag: discovery through the Alt-Svc header only
visit 1                    200 over h2: hello from backend-2
visit 2                    200 over h2: hello from backend-1
visit 3                    200 over h2: hello from backend-2
```

Two explanations fit the HTTP/2 rows, and the lab does not separate them.  
First, visits 2 and 3 reused the open HTTP/2 connection, so there was no new connection on which to try HTTP/3.  
Second (from memory, not verified here), Chromium does not use QUIC discovered through `Alt-Svc` when the certificate chains to a locally installed root rather than a publicly known one.  
Chromium does not use the HTTPS record's `alpn` here either, because the lab's names come from `--host-resolver-rules` mapping, not from DNS. Exercise 03 asks how to tell the explanations apart.

### Where each step was taught

| Step             | What happens                                                               | Taught in     |
| ---------------- | -------------------------------------------------------------------------- | ------------- |
| 01. URL          | Parse, lowercase, IDNA, percent-encoding, fragment stays local             | H01, H07      |
| 02. HSTS         | Rewrite http to https locally; preload list closes the first-visit gap     | H16           |
| 03. DNS          | HTTPS record (alpn, hints), A and AAAA, TTLs, Happy Eyeballs               | H03, H19      |
| 04. TCP or QUIC  | Three-way handshake or QUIC Initial; `TCP_NODELAY`                         | H04, H05, H18 |
| 05. TLS 1.3      | ClientHello with SNI, ALPN, key share; one round trip                      | H14, H15      |
| 06. Certificate  | Chain to a trusted root, dates, name; browser extras                       | H13, H16      |
| 07. HTTP request | Request line and headers, inside TLS records                               | H07, H14      |
| 08. Server path  | Edge terminates TLS, picks a backend, mTLS and HTTP/2 inside, adds headers | H08, H16, H17 |
| 09. Response     | Status, headers, body; Alt-Svc and HSTS                                    | H07, H16, H19 |
| 10. Reuse        | Keep-alive, same TLS session, per-request load balancing                   | H08, H20      |
| 11. Render       | Subresources, multiplexing, connection coalescing                          | H17, H19      |
| 12. HTTP/3       | QUIC with TLS inside, discovered by HTTPS record or Alt-Svc                | H18, H19      |

### Interview angle

- Asked "what happens when you type a URL and press Enter", answer in layers and in order, and name the decision at each layer rather than reciting packets:  
  HSTS decides the scheme, DNS decides the address and (with an HTTPS record) the protocol, TLS decides the version, the certificate and the application protocol, the edge decides the backend.
- Point out the server side; most candidates stop at the response.  
  The user's TLS ends at the edge, the backend sees a different connection, a different TLS client (the edge), possibly a different HTTP version, and learns the user's address only from a header.
- Mention what makes the second request cheap: connection reuse removes DNS, TCP and TLS, which on a real network are most of the time of a small request (H20).

---

## 21.02 The same trace through a failure at every layer

Each layer fails in its own way and leaves its own signature.  
DNS says the name does not exist (NXDOMAIN): the browser shows `ERR_NAME_NOT_RESOLVED`, and no server of the service ever sees a packet.  
TCP is refused by a RST (`ERR_CONNECTION_REFUSED`, immediate) or gets no answer because a firewall drops the SYN (a long wait, then a timeout).  
TLS fails with an alert: a version mismatch, an unknown server name, or a certificate the client rejects, such as an expired one (`ERR_CERT_DATE_INVALID`), and the alert names the reason.  
Past TLS, the edge is reachable but the backend is not: the user gets a 502 or a 504 from the proxy, and only the proxy's error log says why.  
The method is to find the last layer that succeeded, then read that layer's signature on both sides. **[CORE]**

### Locating a failure to a layer

```mermaid
flowchart TD
    A["Request failed"] --> B{"Did DNS return an address?"}
    B -- "No, NXDOMAIN or timeout" --> B1["DNS layer: check the name, the resolver, the zone"]
    B -- "Yes" --> C{"Did TCP connect?"}
    C -- "RST at once" --> C1["TCP: nothing listens, wrong port or service down"]
    C -- "Timeout" --> C2["TCP: SYN dropped by a firewall, wrong address, host down"]
    C -- "Yes" --> D{"Did the TLS handshake finish?"}
    D -- "Alert from the server" --> D1["TLS: version, SNI, client certificate, cipher"]
    D -- "Client rejected the certificate" --> D2["PKI: dates, name, chain, trust store"]
    D -- "Yes" --> E{"Which status came back?"}
    E -- "502" --> E1["Edge could not reach or talk to the backend"]
    E -- "504" --> E2["Backend too slow for the edge's timeout"]
    E -- "200, 4xx or other 5xx" --> E3["Application semantics, outside this track"]
```

### The failure matrix

Each row was produced in Lab 03 and Lab 04 against the stack of 21.01, with one thing broken.

| Layer | What was broken                          | Chromium shows             | curl says                            | The server side shows                                    |
| ----- | ---------------------------------------- | -------------------------- | ------------------------------------ | -------------------------------------------------------- |
| DNS   | Name does not exist                      | `ERR_NAME_NOT_RESOLVED`    | exit 6, Could not resolve host       | Only the DNS server, which answered NXDOMAIN             |
| TCP   | Nothing listens on the port              | `ERR_CONNECTION_REFUSED`   | exit 7, Couldn't connect, after 0 ms | Nothing in any log; the kernel answered the SYN with RST |
| TCP   | Firewall drops the SYN                   | Still waiting after 5 s    | exit 28, Timeout after 3002 ms       | Nothing in any log; three SYNs on the wire, no answer    |
| TLS   | Client offers TLS 1.2, server needs 1.3  | (not tried)                | exit 35, alert protocol version      | `s_server`: unsupported protocol                         |
| TLS   | Server certificate expired               | `ERR_CERT_DATE_INVALID`    | exit 60, certificate has expired     | `s_server`: alert certificate expired, number 45         |
| TLS   | No certificate for the requested SNI     | `ERR_SSL_PROTOCOL_ERROR`   | exit 35, alert internal error        | Caddy: nothing at its default log level                  |
| TLS   | Client has no certificate, mTLS required | `ERR_SOCKET_NOT_CONNECTED` | exit 55, Connection reset by peer    | backend: peer sent no certificates                       |
| HTTP  | Backend slower than the edge's timeout   | Chromium's own error page  | exit 0, HTTP 504                     | Caddy: timeout awaiting response headers, status 504     |
| HTTP  | Both backends stopped                    | An empty page, status 502  | exit 0, HTTP 502                     | Caddy: dial tcp ... connection refused, status 502       |

Three patterns run through the table.  
The lower the layer, the less the service's own logs can say: DNS and TCP failures happen before any application process sees a byte.  
TLS failures are logged by whichever side detected the problem, and the other side sees only an alert code. HTTP failures behind a proxy reach the user as a bare status code,  
and the reason exists only in the proxy's error log.

### DNS: NXDOMAIN

```text
-- https://nx.shop.test:8443/
   61.0 ms  DNS    HTTPS _8443._https.nx.shop.test -> no record (NXDOMAIN or NODATA): nothing learned, so TCP, and ALPN decides the protocol
   63.4 ms  STOP   FAILED at the DNS layer: A nx.shop.test: rcode 3, NXDOMAIN: the name does not exist (a browser shows ERR_NAME_NOT_RESOLVED)
```

The client asked for the HTTPS record first and got NXDOMAIN; that is not an error, because most names have no HTTPS record, so the trace carried on.  
NXDOMAIN for the A record is fatal: there is nowhere to connect. The same answer through `dig`:

```text
;; ->>HEADER<<- opcode: QUERY, status: NXDOMAIN, id: 47422
```

curl used the machine's own resolver rather than the lab's DNS server, and failed the same way because no resolver knows `nx.shop.test`.  
What to check in practice: a typo, a record that was never created or was deleted, a zone that is not delegated (the parent has no NS records pointing at the servers that hold it),  
or a split-horizon setup in which the name exists only inside the company's network.  

Resolvers cache NXDOMAIN too (negative caching, RFC 2308, from memory: for the time given in the zone's SOA record), so a record created after a failed lookup can stay invisible for a while.  
A resolver that does not answer at all is a different signature: a timeout, `ERR_NAME_NOT_RESOLVED` again in Chromium after its retries (from memory),  
and `SERVFAIL` when a resolver cannot reach the authoritative servers or DNSSEC validation fails.

### TCP: refused, and dropped

```text
-- https://www.shop.test:8444/
   87.5 ms  DNS    AAAA www.shop.test -> no AAAA record (NODATA)
   99.4 ms  STOP   FAILED at the TCP layer: Connection refused (connect failed): the SYN was answered with a RST, nothing listens on 127.0.0.1:8444
-- https://www.shop.test:8446/
   65.8 ms  DNS    AAAA www.shop.test -> no AAAA record (NODATA)
 3072.4 ms  STOP   FAILED at the TCP layer: no SYN-ACK within 3000 ms: dropped by a firewall, or the host is down
```

The wire shows why one failed at once and the other after three seconds:

```text
15:09:38.405098 IP 127.0.0.1.34764 > 127.0.0.1.8444: Flags [S]
15:09:38.405116 IP 127.0.0.1.8444 > 127.0.0.1.34764: Flags [R.]
15:09:39.648036 IP 127.0.0.1.42714 > 127.0.0.1.8446: Flags [S]
15:09:40.666429 IP 127.0.0.1.42714 > 127.0.0.1.8446: Flags [S]
15:09:41.690425 IP 127.0.0.1.42714 > 127.0.0.1.8446: Flags [S]
```

On port 8444 the kernel answered the SYN with RST and ACK (`[R.]`) in 18 microseconds: nothing listens there.  
On port 8446 an `iptables` rule dropped every SYN, so the client retransmitted it after 1 s and again 1 s later, until its own 3-second timeout.  
The retransmissions were one second apart, not doubling, because this Linux 6.18 kernel has `net.ipv4.tcp_syn_linear_timeouts=4` (four linear retries before exponential backoff, read with `sysctl` on the lab machine).  
Without an application timeout, `tcp_syn_retries=6` decides how long `connect` waits; from memory, about 127 s on kernels without linear timeouts.  
Chromium was still waiting when Playwright gave up after 5 s:

```text
TCP: RST                   net::ERR_CONNECTION_REFUSED at https://www.shop.test:8444/
TCP: SYN dropped           Timeout 5000ms exceeded.
```

What to check: refused means the address is right and the port is wrong or the service is down (or a firewall configured to reject rather than drop);  
a timeout means a firewall, a security group, a wrong address, or a host that is down.  
A load balancer with no healthy targets can show either, depending on the product.

### TLS: version, unknown name, expired certificate

A client that offers only TLS 1.2 against a server that accepts only TLS 1.3, then a TLS 1.3 client against a server whose certificate expired on 31 January 2025:

```text
-- https://www.shop.test:8445/ offering TLS 1.2 only
  254.3 ms  TLS    ClientHello: TLSv1.2, SNI www.shop.test, ALPN [http/1.1]
  291.1 ms  STOP   FAILED at the TLS layer: (protocol_version) Received fatal alert: protocol_version
-- https://www.shop.test:8445/ (TLS 1.3, expired certificate)
  253.8 ms  TLS    ClientHello: TLSv1.3, SNI www.shop.test, ALPN [http/1.1]
  393.1 ms  STOP   FAILED at the TLS layer: (certificate_expired) PKIX path validation failed: java.security.cert.CertPathValidatorException: validity check failed  [root cause: CertificateExpiredException: NotAfter: Fri Jan 31 00:00:00 UTC 2025]
```

In the first case the server detected the problem and sent `protocol_version`.  
In the second the client detected it and sent `certificate_expired` (45) to the server.  
The server's log is the mirror image: it logs what it detected itself ("unsupported protocol") and what it was told ("alert certificate expired ... number 45").  
The third line is one connection that closed without any alert, which the module does not attribute to a particular client.

```text
-- openssl s_server's log
error:0A000126:SSL routines:ssl3_read_n:unexpected eof while reading:../ssl/record/rec_layer_s3.c:316:
error:0A000102:SSL routines:tls_early_post_process_client_hello:unsupported protocol:../ssl/statem/statem_srvr.c:1657:
error:0A000415:SSL routines:ssl3_read_bytes:sslv3 alert certificate expired:../ssl/record/rec_layer_s3.c:1599:SSL alert number 45
```

The Rust probe reports the same expired certificate with the exact times rustls compared, and also shows the edge refusing a name it has no certificate for:

```text
-- SNI shop.test, a name the edge has no certificate for
    0.1 ms  TCP: connected to 127.0.0.1:8443
    1.7 ms  TLS: TLSv1_3, TLS13_AES_128_GCM_SHA256, ALPN none
    1.7 ms  TLS handshake FAILED: received fatal alert: InternalError  ->  the server sent the TLS alert InternalError and closed
-- the expired certificate
    0.1 ms  TCP: connected to 127.0.0.1:8445
    5.4 ms  TLS: TLSv1_3, TLS13_AES_256_GCM_SHA384, ALPN none
    5.4 ms  TLS handshake FAILED: invalid peer certificate: certificate expired: verification time 1796915386 (UNIX),  
            but certificate is not valid after 1738281600 (58633786 seconds ago)  ->  the server's certificate is not acceptable;  
            this client sends an alert and closes
```

For SNI `shop.test` the probe received no certificate at all (its TLS line has no server certificate name, and the suite on it is only what rustls had recorded when the alert arrived).  
The edge failed while choosing a certificate and sent `internal_error`.  
From memory, Go's TLS stack sends `internal_error` when the certificate callback returns an error, which Caddy's does for a name it does not serve;  
other servers send `unrecognized_name` (112) or present a default certificate, which the client then rejects as a name mismatch.  

Caddy logged nothing about these handshakes at its default level, so this failure is visible only from the client side unless the edge's TLS logging is turned up.

The browser rows:

```text
TLS: expired certificate   net::ERR_CERT_DATE_INVALID at https://www.shop.test:8445/
TLS: unknown SNI           net::ERR_SSL_PROTOCOL_ERROR at https://shop.test:8443/
```

`ERR_CERT_DATE_INVALID` is shown as a full-page warning.  
From memory: the user may click through it on an ordinary site, but not on a host with HSTS, where certificate errors are not bypassable (RFC 6797).  
The curl rows for the three TLS cases:

```text
www.shop.test:8445   exit 35: OpenSSL/3.0.13: error:0A00042E:SSL routines::tlsv1 alert protocol version  (TLS 1.2 only)
www.shop.test:8445   exit 60: SSL certificate problem: certificate has expired
shop.test:8443       exit 35: OpenSSL/3.0.13: error:0A000438:SSL routines::tlsv1 alert internal error
```

curl's "tlsv1 alert" is OpenSSL's wording for any alert received, whatever the TLS version in use.

### TLS: a client certificate that is required and missing

The backends demand a client certificate from the internal CA. A client without one, connecting straight to a backend:

```text
-- no client certificate
    0.1 ms  TCP: connected to 127.0.0.1:9001
    2.8 ms  TLS: TLSv1_3, TLS13_AES_256_GCM_SHA384, ALPN http/1.1, server certificate CN=backend.internal
    2.8 ms  TLS (after the handshake) FAILED: received fatal alert: CertificateRequired  ->  the server sent the TLS alert CertificateRequired and closed
-- the backend's log
backend-1: TLS handshake with 127.0.0.1:52308 failed: peer sent no certificates
```

The probe reports the failure "after the handshake".  
In TLS 1.3 the client's certificate (here, an empty one) and its Finished are the client's last handshake messages,  
so the client considers the handshake complete and may already have sent its request when the server's `certificate_required` alert (116) arrives (H15).  

In TLS 1.2 the server's Finished comes last, so the same rejection reaches a client that is still waiting inside the handshake (Exercise 07 runs it).  
This is why the symptom on other clients varies with timing: curl reported a reset while sending, and Chromium, across runs of the same lab, reported `ERR_SOCKET_NOT_CONNECTED`, `ERR_CONNECTION_RESET` and `ERR_CONNECTION_REFUSED`.  
The backend's log line is the reliable signature.

```text
backend.internal:9001 exit 55: Send failure: Connection reset by peer
TLS: mTLS backend          net::ERR_SOCKET_NOT_CONNECTED at https://backend.internal:9002/
```

### HTTP: 504 and 502 from the proxy

When the edge is healthy and the backend is not, TLS to the user succeeds and the failure arrives as a status code.  
A request to `/slow/5000`, which the backend answers after 5 seconds, against an edge that waits 2 seconds for response headers; then the same edge with both backends stopped:

```text
-- GET /slow/5000 (the backend answers after 5 s, the edge waits 2 s for response headers)
   61.6 ms  DNS    HTTPS _8443._https.www.shop.test -> priority 1, target ".", alpn=h3,h2, ipv4hint=127.0.0.1, TTL 300
  367.3 ms  HTTP   GET /slow/5000 HTTP/1.1, 90 bytes, encrypted in TLS records
 2370.4 ms  HTTP   HTTP/1.1 504 Gateway Timeout, 0 body bytes:
-- both backends stopped
   70.5 ms  DNS    HTTPS _8443._https.www.shop.test -> priority 1, target ".", alpn=h3,h2, ipv4hint=127.0.0.1, TTL 300
  430.5 ms  HTTP   GET / HTTP/1.1, 81 bytes, encrypted in TLS records
  451.9 ms  HTTP   HTTP/1.1 502 Bad Gateway, 0 body bytes:
```

The 504 came 2.0 s after the request was sent: the edge's `response_header_timeout`.  
The 502 came at once: the edge's connection to the backend was refused. Neither response says why; the edge's error log does:

```text
15:09:51.665  error  "http2: timeout awaiting response headers"  GET /slow/5000 (HTTP/2.0)  status 504
15:09:59.173  error  "http2: timeout awaiting response headers"  GET /slow/5000 (HTTP/2.0)  status 504
15:10:02.608  error  "http2: timeout awaiting response headers"  GET /slow/5000 (HTTP/1.1)  status 504
15:10:04.171  error  "dial tcp 127.0.0.1:9001: connect: connection refused"  GET / (HTTP/1.1)  status 502
15:10:04.255  error  "dial tcp 127.0.0.1:9002: connect: connection refused"  GET / (HTTP/2.0)  status 502
15:10:04.626  error  "dial tcp 127.0.0.1:9001: connect: connection refused"  GET / (HTTP/2.0)  status 502
```

The first three lines are the 504s for curl, Chromium and `Trace.java`; the last three the 502s, alternating backends by round robin.  
The log also shows that every request to the backends used HTTP/2, whatever the client spoke.  
Chromium showed its own error page for the 504 and an empty page for the 502; both responses had an empty body, and the lab does not explain why Chromium treated them differently:

```text
HTTP: backend too slow     HTTP 504 with an empty body: Chromium shows its own error page instead
HTTP: backends down        502 over h2: (empty body)
```

The distinction that matters for operations: a 502 means the edge never got a valid response (connection refused, reset, TLS failure towards the backend, a malformed response); a 504 means the backend accepted the request and did not answer in time, so it may still be doing the work.  
Retrying a 504 for a request that is not idempotent can therefore do the work twice (21.05, Chapter 05).  
A 503 usually means the proxy itself decided not to try: no healthy backend, or load shedding (from memory, product dependent).  
A failure of the edge's own mTLS handshake to a backend, for example an expired internal certificate, also reaches the user as a 502, with the TLS reason only in the edge's log.

### What the logs show, by layer

| Layer | Client-side evidence                             | Server-side evidence                               | On the wire                                     |
| ----- | ------------------------------------------------ | -------------------------------------------------- | ----------------------------------------------- |
| DNS   | Resolver error, NXDOMAIN or timeout              | Authoritative server's query log, if it keeps one  | Query and response, rcode 3                     |
| TCP   | Refused at once, or a connect timeout            | None: the kernel answers, or nothing does          | SYN then RST, or repeated SYNs                  |
| TLS   | The alert received, or the reason it rejected    | The alert sent, or the alert received, by code     | Alert record (encrypted in TLS 1.3 after Hello) |
| PKI   | The exact check that failed (dates, name, chain) | Alert 42 to 48 received from the client            | Alert record                                    |
| HTTP  | Status code only (502, 503, 504)                 | Proxy error log with the reason and the request ID | Encrypted; the proxy's logs are the only view   |

### Interview angle

- Given "users report the site is down", ask which error they see before guessing: the browser error names the layer.  
  `ERR_NAME_NOT_RESOLVED` is DNS, `ERR_CONNECTION_REFUSED` and `ERR_CONNECTION_TIMED_OUT` are TCP, `ERR_CERT_*` is PKI, `ERR_SSL_PROTOCOL_ERROR` is a TLS negotiation failure, and a 502 or 504 page means the edge is fine and the problem is behind it.
- Explain who logs a TLS failure: the side that detects it logs the reason and sends an alert, the other side logs only the alert's code.  
  An expired server certificate is therefore diagnosed from the client's error, and the server's log says only "the client sent alert 45".
- Know the 502 and 504 difference and its consequence for retries. A senior answer adds that a proxy's timeouts must be ordered against the client's and the backend's (21.03).

---

## 21.03 Design scenario: TLS and HTTP architecture for a multi-region public API

Put the users' TLS as close to them as possible: an edge layer in many locations, reached through an anycast address or GeoDNS, terminates TLS 1.3 and speaks HTTP/3 with HTTP/2 and HTTP/1.1 fallback.  
Behind it, the edge keeps warm, re-encrypted HTTP/2 connections to regional gateways, and every hop inside uses mutual TLS with short-lived certificates from an internal CA, so that a service knows which service is calling and network location grants nothing.  

Public certificates come from ACME with two CAs, CAA records and automated renewal, internal ones from an automated issuer; nothing is renewed by hand.  
Failover is per request at the edge for requests that are safe to retry, and timeouts shrink from the outside in.  
HSTS with preload, shared and rotated ticket keys, Connection-ID-aware load balancing for QUIC, and a request ID minted at the edge complete the design. **[DEEP]**

### The brief

A company offers a public REST and gRPC API for payments-adjacent data.  
Clients are browsers (a dashboard), mobile apps, and partners' servers.  
It runs in three regions (US east, EU west, Asia Pacific southeast), active-active for reads and writes on a replicated datastore (the datastore is outside this track; D-track material).  
Targets: 99.95% availability, p99 under 300 ms for users within 50 ms of an edge, no single region or CA able to take the API down, and no certificate ever renewed by a person.

### The architecture

```mermaid
flowchart LR
    U["Browsers, apps, partner servers"] --> DNS["DNS: anycast name, HTTPS record alpn h3,h2"]
    U --> P1
    subgraph EDGE["Edge layer, one anycast address, many locations"]
        P1["Edge location near the user"]
        P2["Another edge location"]
    end
    P1 -- "TLS 1.3, h2, warm pool" --> G1
    P1 -. "failover, idempotent requests" .-> G2
    subgraph R1["Region US east"]
        G1["Regional gateway"] -- "mTLS, h2 or gRPC" --> A1["Service A"]
        A1 -- "mTLS" --> B1["Service B"]
    end
    subgraph R2["Region EU west"]
        G2["Regional gateway"] -- "mTLS, h2 or gRPC" --> A2["Service A"]
    end
    CA1["Public CAs via ACME"] -. "edge certificates" .-> P1
    CA2["Internal CA"] -. "workload certificates, hours" .-> A1
```

### The decisions

**01. Getting users to an edge.** Two mechanisms exist (H03).  
**Anycast** announces the same IP address from every edge location with BGP, the internet's routing protocol, so each user's packets go to the nearest location by routing, and a location that fails stops announcing and its traffic moves within seconds to minutes (from memory).  
**GeoDNS** answers each DNS query with the address of a location chosen by the resolver's (or, with the EDNS Client Subnet option, the user's) location; failover is bounded by record TTLs and by resolvers that ignore them.  
Choose anycast for the edge (most CDNs do) and keep health-checked DNS records with short TTLs for the regions behind the edge, where the edge, not users' resolvers, does the lookups.  
Publish an HTTPS record (`alpn="h3,h2"`) so clients can start with HTTP/3 on the first connection (21.01 step 03).

**02. Where TLS ends.** At the edge, near the user: a TLS 1.3 handshake costs one round trip, and a round trip to an edge 10 ms away is a fraction of one to a region 150 ms away (H20).  
The edge holds the private keys of the public names, which makes every edge location part of the security boundary; providers that cannot hold keys in every location use remote signing with the key in a central hardware module (Cloudflare's "Keyless SSL", from memory).  
Edge to region is a second TLS connection, never plaintext, kept open in warm pools so that a user's request does not pay for it (H20, Lab 03 there).

**03. Protocols at each hop.** At the edge: HTTP/3, HTTP/2 and HTTP/1.1, all over TLS 1.3, with TLS 1.2 kept only for old partner clients, limited to ECDHE key exchange and AEAD ciphers (H14).  
HTTP/3 helps most on the last mile, where loss, mobility and long round trips are (H18, H19); UDP must always have a TCP fallback, because some networks block UDP 443.  
Inside: HTTP/2, and gRPC over it. Data-centre links have little loss and no NAT rebinding, so QUIC's gains are small there, while HTTP/2 over long-lived connections already multiplexes, and the tooling (proxies, meshes, load balancers, debuggers) is mature.  
21.01 showed the translation working: the user spoke HTTP/1.1, the backend received HTTP/2.

**04. Mutual TLS inside.** Every internal hop is mTLS with certificates from an internal CA that the public never trusts and that never signs public names (H13).  
The certificate identifies a workload, not a machine: from memory, the common form is a URI subjectAltName such as `spiffe://example.internal/ns/payments/sa/ledger`  
(SPIFFE, a standard for workload identity), and authorization rules name these identities ("the ledger may call the vault"), so that reaching the network grants nothing.  

Lifetimes are hours to a day, issued and rotated by an agent or a service-mesh sidecar, which makes revocation mostly unnecessary: a stolen key stops working soon.  
Lab 04 shows what the backend enforces: no certificate, rejected; TLS 1.2, rejected; the edge's certificate, accepted and identified.

```text
-- the edge's client certificate
    0.1 ms  TCP: connected to 127.0.0.1:9001
    3.3 ms  TLS: TLSv1_3, TLS13_AES_256_GCM_SHA384, ALPN http/1.1, server certificate CN=backend.internal
    3.4 ms  HTTP: HTTP/1.1 200 OK, 202 bytes in all
            x-backend: backend-1
            x-backend-saw: HTTP/1.1 from CN=edge
-- the edge's certificate, TLS 1.2 only
    0.1 ms  TCP: connected to 127.0.0.1:9001
    0.8 ms  TLS handshake FAILED: received fatal alert: ProtocolVersion  ->  the server sent the TLS alert ProtocolVersion and closed
```

Rotating the internal root is planned like a schema migration: publish the new root in every trust bundle first, then issue from it,  
then remove the old root after the longest certificate lifetime has passed.

**05. Certificate automation.** Public certificates come from ACME (H16). Configure two CAs so that one CA's outage or distrust does not stop renewal,  
publish CAA records listing exactly those CAs (H13), and renew at about two thirds of the lifetime.  
Lifetimes are falling: from memory, the CA/Browser Forum's ballot SC-081 caps public certificates at 200 days from March 2026, 100 days from March 2027 and 47 days from March 2029,  
which makes manual renewal impossible in practice. Use the http-01 or tls-alpn-01 challenge where each edge location can answer for the name, and dns-01 where it cannot or for wildcard names.  

Watch expiry from outside as a backstop, because automation fails silently.  
Lab 04 runs a private ACME CA and an edge with no certificate in its configuration:

```text
-- the edge's log
"msg":"obtaining certificate"
"msg":"trying to solve challenge"
"msg":"served key authentication certificate"
"msg":"validations succeeded; finalizing order"
"msg":"certificate obtained successfully"
-- the certificate it now serves
subject=
issuer=CN = H21 ACME CA - ECC Intermediate
notBefore=Dec 10 15:09:04 2026 GMT
notAfter=Dec 11 03:10:04 2026 GMT
X509v3 Subject Alternative Name: critical
    DNS:www.shop.test
certificate obtained by ACME
```

The edge asked for a certificate, the CA connected back to the edge on port 443 to check the challenge (the full log names it `tls-alpn-01`),  
and the edge received a certificate valid for about 12 hours, Caddy's default for its internal CA.  
The subject is empty: modern certificates carry the name only in the subjectAltName, which is the field clients check.

**06. Resumption and 0-RTT across many servers.** A session ticket is encrypted with a key the server holds; a ticket issued by one edge server is useless at another unless they share ticket keys (H15, H16).  
Share them within an edge location, rotate them often (for example hourly, keeping the previous key for decryption), and keep them in memory only,  
because whoever steals a ticket key can decrypt the sessions resumed with it until it rotates.  
Allow 0-RTT only for requests that are safe to replay, such as GET, or not at all for an API whose writes move money; an attacker can replay 0-RTT data (H15).

**07. QUIC behind load balancers.** A QUIC connection is identified by its Connection ID, not by the address and port, so a client that changes networks keeps its connection (H18).  
A layer-4 load balancer that routes by address and port breaks that; it must route by Connection ID, with server IDs encoded in the IDs the servers choose (the IETF QUIC-LB draft, from memory).  
Advertise HTTP/3 only where this works, and keep TCP listening on the same port.

**08. HSTS, and plain http for an API.** Send `Strict-Transport-Security: max-age=31536000; includeSubDomains` and submit the domain to the preload list, but only after confirming that every subdomain serves https, because `includeSubDomains` applies to all of them (21.05, Chapter 04).  

API clients that are not browsers ignore HSTS, so the API host should not answer plain http with a redirect at all: by the time a redirect is sent,  
the request and its credentials have already crossed the network in clear.  
Refuse it, or do not listen on port 80 for the API name.

**09. Failover and retries.** The edge health-checks the regions and sends each request to the nearest healthy one.  
A request that failed before it reached a backend (connection refused, TLS failure, no healthy target: the 502 class of 21.02) can be retried in another region whatever its method.  
A request that reached a backend and timed out (the 504 class) is retried only if it is idempotent or carries an idempotency key that the backend honours (R-track material).  
Cap retries with a budget, for example 10% extra load, so that retries cannot multiply an outage.

**10. Timeouts, from the outside in.** Each hop's timeout must be longer than the sum of what it waits for: client 30 s, edge 25 s, gateway 20 s, service to its database 15 s, for example.  
If the edge gives up before the service does, the user gets a 504 while the service finishes the work, and a retry does it again.  
21.02's 504 is the edge giving up after 2 s while the backend was still sleeping.

**11. The user's identity and address.** Behind the edge, the TCP peer is the edge.  
The user's address travels in `X-Forwarded-For` or the PROXY protocol header (H08), and the backend must trust those only from the edge's own addresses or its mTLS identity,  
or anyone can forge them. 21.01's backends saw `x-forwarded-for=127.0.0.1` from `CN=edge`.

**12. Observability.** The edge mints a request ID (or a W3C `traceparent`) and every hop logs it.  
Edge access logs record TLS version, cipher, SNI, ALPN and handshake time; dashboards show handshake failures by alert code,  
because a spike in alert 45 or 48 from clients means a certificate problem at the edge, and a spike in 502s with TLS errors in the edge's error log means one inside.  
A synthetic probe in each region runs the 21.01 trace from outside every minute and reports the layer at which it failed, which turns "the API is down" into "DNS in Asia" or "TLS on EU edges".

### Failure modes of the design

| Failure                         | Blast radius without the design               | What contains it                                                |
| ------------------------------- | --------------------------------------------- | --------------------------------------------------------------- |
| One region down                 | Users routed there fail until DNS TTLs expire | Edge health checks and per-request failover to another region   |
| One edge location down          | Users near it fail                            | Anycast withdraws the route; traffic moves to the next location |
| Public CA outage or distrust    | Renewals fail; certificates expire in days    | Two ACME CAs, CAA for both, renewal at two thirds of lifetime   |
| Internal certificate expiry     | 502 for every request to that service         | Short-lived certificates issued and rotated by an agent, alerts |
| UDP blocked on a user's network | HTTP/3 never connects                         | TCP fallback always available; browsers race or fall back       |
| Ticket key stolen               | Resumed sessions decryptable                  | Rotation, keys in memory only, 0-RTT off for writes             |
| Backend slow                    | 504s, duplicate work on retries               | Ordered timeouts, idempotency keys, retry budget                |

### Interview angle

- Structure the answer by hop (user to edge, edge to region, service to service) and, for each, state the protocol, where TLS ends, who holds which keys,  
  and how certificates are renewed. Interviewers listen for the boundary: where the public PKI stops and the internal one starts.
- Justify HTTP/3 at the edge and HTTP/2 inside with the network conditions of each hop, not with novelty.
- Name the operational failures that actually take APIs down (expired certificates, timeout inversions, retry storms, DNS TTLs during failover) and the mechanism that prevents each.

---

## 21.04 Interview question bank, grouped by layer

The questions below are the ones interviewers ask about HTTP and HTTPS, grouped by the layer of 21.01, each with a model answer of a few sentences and the module that has the depth.  
A strong answer names the mechanism, the trade-off, and one consequence for a system's design. **[CORE]**

### URL, browser and HSTS

**Q01. What is sent to the server from `https://a.example/p?q=1#s`?**  
The host `a.example` in SNI and in the `Host` header (or `:authority` in HTTP/2 and 3), and the request target `/p?q=1`.  
The fragment `#s` stays in the browser.  
The scheme decides port 443 and TLS. (H07, 21.01 step 01)

**Q02. What does HSTS protect against, and what is its weakness?**  
It stops a browser from ever using plain http for the host, which defeats SSL stripping, where an attacker answers the first plain-http request.  
Its weakness is the first visit, before the header has been seen; the preload list closes that gap.  
It also makes certificate errors non-bypassable. (H16)

**Q03. Why should an API not redirect http to https?**  
The client has already sent the request, including any token, in clear before the redirect arrives, and API clients ignore HSTS. Refuse plain http instead. (21.03 decision 08)

### DNS

**Q04. What does the HTTPS DNS record add?**  
It tells the client before connecting which protocols the service supports (`alpn`), where to connect (target, port, address hints) and optionally an ECH configuration.  
A client can use HTTP/3 on the first connection instead of learning about it from `Alt-Svc` after a TCP one. (H19, 21.01 step 03)

**Q05. NXDOMAIN against NODATA?**  
NXDOMAIN: the name does not exist. NODATA: the name exists without a record of that type, for example no AAAA.  
Both are cached for the time in the zone's SOA (from memory).  
A client falls back from AAAA NODATA to IPv4; it cannot fall back from NXDOMAIN. (H03, 21.02)

**Q06. Why does DNS-based failover take longer than the TTL suggests?**  
Resolvers and clients cache answers, some ignore low TTLs, and long-lived connections do not look the name up again at all.  
Anycast or failover behind a stable edge address avoids depending on caches. (H03, 21.03 decision 01)

**Q07. What is Happy Eyeballs?**  
A client with both IPv6 and IPv4 addresses starts IPv6, and if it does not connect within a short delay (about 250 ms, from memory) starts IPv4 in parallel and uses whichever connects first,  
so a broken IPv6 path costs a fraction of a second rather than a timeout. (H03)

### TCP and QUIC

**Q08. Connection refused against connection timed out?**  
Refused: the host answered the SYN with a RST, nothing listens on the port; it is immediate.  
Timed out: no answer, because a firewall dropped the SYN or the host is down; the client retransmits SYNs and waits. (H04, 21.02)

**Q09. Why set `TCP_NODELAY` on HTTP clients and servers?**  
Nagle's algorithm holds a small write until earlier data is acknowledged; combined with delayed acknowledgements on the other side,  
it adds up to tens of milliseconds to request and response patterns. (H04)

**Q10. What does QUIC change for the handshake and for loss?**  
QUIC carries TLS 1.3 inside its own handshake, so transport and encryption take one round trip together, and it delivers streams independently,  
so a lost packet delays only the streams whose data it carried, not all of them as in TCP. (H18)

**Q11. What breaks when QUIC runs behind an ordinary layer-4 load balancer?**  
Connection migration: a client that changes address keeps its Connection ID, but a balancer that hashes address and port sends the packets to another server,  
which does not know the connection. Route by Connection ID. (H18, 21.03 decision 07)

### TLS

**Q12. Walk through a TLS 1.3 handshake.**  
The client sends ClientHello with versions, cipher suites, a key share, SNI and ALPN.  
The server answers ServerHello with its key share, and then, already encrypted, its extensions, certificate, a signature over the handshake (CertificateVerify) and Finished.  
The client checks the certificate and signature, sends Finished, and can send the request in the same flight: one round trip. (H15)

**Q13. What do SNI and ALPN do, and are they encrypted?**  
SNI names the host so a server with many names picks the right certificate; ALPN agrees the application protocol (h2, http/1.1) inside the handshake, saving a round trip.  
Both are in the ClientHello, in clear, unless Encrypted Client Hello is used. (H15, H16)

**Q14. What does a TLS alert tell you, and who sends it?**  
The side that detects the problem sends a fatal alert with a code and closes.  
`protocol_version` (70) is a version mismatch, `certificate_expired` (45) and `unknown_ca` (48) are sent by a client rejecting a certificate,  
`certificate_required` (116) by a server that wanted a client certificate. The receiver logs only the code. (21.02)

**Q15. Why is a missing client certificate reported after the handshake in TLS 1.3?**  
The client's certificate and Finished are its last handshake messages; it considers the handshake done and may send data before the server's verdict arrives.  
The failure then surfaces on the next read or write, often as a reset. (H15, 21.02)

**Q16. What are session resumption and 0-RTT, and what is the risk?**  
A resumed connection uses a key from an earlier session (a ticket) to skip certificate work; 0-RTT also sends the request in the first flight.  
0-RTT data can be replayed by an attacker, so only idempotent requests may use it.  
Ticket keys must be shared across servers and rotated. (H15, H20)

### Certificates and PKI

**Q17. What exactly does a client check in a server certificate?**  
That the chain ends at a root in its trust store with valid signatures, that every certificate is within its dates and allowed for its use (basic constraints,  
key usage, extended key usage), and that the host name matches a subjectAltName (the common name is no longer used).  
Browsers add Certificate Transparency and revocation checks. (H13)

**Q18. Why are certificate lifetimes getting shorter, and what does it force?**  
Revocation does not work well, so short lifetimes limit how long a compromised key or a misissued certificate stays useful.  
It forces automation: ACME everywhere, renewal well before expiry, and monitoring of expiry from outside.  
(H16, 21.03 decision 05)

**Q19. What is a CAA record?**  
A DNS record naming the CAs allowed to issue certificates for a domain.  
CAs must check it before issuing, so it limits the damage of a CA being tricked into issuing for the domain. (H13)

**Q20. What is mTLS for, and how is it deployed at scale?**  
It authenticates the client to the server with a certificate, so services know which service is calling.  
At scale, an internal CA issues workload certificates with short lifetimes through an agent or a service mesh, and authorization is by identity, not by network address. (H13, 21.03 decision 04)

**Q21. A browser says `ERR_CERT_DATE_INVALID` but curl from your laptop works. Causes?**  
The user's clock is wrong, a different edge server or location serves an older certificate (one location missed a renewal),  
or the user is behind an interception proxy that re-signs traffic with its own certificate.  
Compare the certificate the user receives with yours. (H13, H16)

### HTTP/1.1, HTTP/2, HTTP/3

**Q22. What is head-of-line blocking, at each version?**  
HTTP/1.1: one request at a time per connection, so a slow response blocks the next. HTTP/2: many streams on one connection, but a lost TCP packet blocks every stream until it is retransmitted.  
HTTP/3: streams are independent in QUIC, so loss blocks only the affected stream. (H07, H17, H19)

**Q23. How does a browser find out a server supports HTTP/3?**  
From the HTTPS DNS record's `alpn`, or from an `Alt-Svc: h3=":443"` header on an earlier HTTP/1.1 or HTTP/2 response,  
after which it tries QUIC on later connections and falls back to TCP if UDP fails. (H19, 21.01 step 12)

**Q24. What is connection coalescing?**  
An HTTP/2 or HTTP/3 client reuses one connection for a second host name when the certificate covers both and the name resolves to the same address, saving a handshake.  
It surprises operators when a request for one host lands on a server configured for another (421 Misdirected Request is the server's way out). (H17)

**Q25. Why HTTP/2 rather than HTTP/3 between services?**  
Inside a data centre, loss is rare and addresses do not change, so QUIC's main gains vanish, while HTTP/2 tooling, kernel offloads and load balancer support are mature.  
gRPC runs on HTTP/2. (21.03 decision 03)

### Proxies and load balancers

**Q26. What changes for the backend when an edge terminates TLS?**  
The backend's TCP and TLS peer is the edge, not the user: the user's address arrives in `X-Forwarded-For` or the PROXY protocol,  
the user's protocol version may differ from the one the backend sees, and the backend authenticates the edge (mTLS), not the user. (H08, 21.01 step 08)

**Q27. 502 against 504?**  
502: the proxy got no valid response, because it could not connect, the TLS handshake to the backend failed, or the response was malformed.  
504: the backend accepted the request and did not answer within the proxy's timeout, so it may still be working.  
The reason is only in the proxy's error log. (21.02)

**Q28. Layer-4 against layer-7 load balancing?**  
Layer 4 balances TCP or UDP connections without reading them: fast, protocol-agnostic, but per connection.  
Layer 7 terminates TLS and HTTP, balances per request, routes by path or header, and can retry, at the cost of holding keys and doing the TLS work. (H08, H16)

**Q29. Why must `X-Forwarded-For` be handled with care?**  
Any client can send the header. Trust only the entries added by your own proxies, identified by their addresses or mTLS identity, or rate limits and audit logs record forged addresses. (H08)

### Performance

**Q30. How many round trips does a cold HTTPS request take?**  
TCP and TLS 1.3: DNS (one, if not cached), TCP (one), TLS (one), then the request (one): about four.  
With TLS 1.2, five.  
With HTTP/3, three, since QUIC combines transport and TLS.  
On a reused connection, one. (H20)

**Q31. Why does an edge near users speed up an API whose data is far away?**  
The handshakes' round trips become short ones to the edge, and the edge forwards the request over a warm,  
already-open connection to the origin, so only one long round trip remains. (H20)

**Q32. Why is a 14 KB response sometimes two round trips on a new connection?**  
TCP's initial window is 10 packets, about 14,600 bytes of payload; headers, TLS records and anything else the server sends in the same flight (H20 found TLS session tickets) push it past the window. (H20)

### Operations and debugging

**Q33. The site is down for some users. First questions?**  
Which error they see (it names the layer), from where (one region, one network, everyone), since when (a deploy, a certificate renewal), and for which protocol (HTTP/3 only points at UDP).  
Then reproduce from their side with a layer-by-layer client. (21.02)

**Q34. How do you see inside TLS traffic you own?**  
Log the session keys (`SSLKEYLOGFILE` for browsers and curl, a key log callback in rustls or Go) and give the file to Wireshark, or read the proxy's own logs.  
Never turn off verification to debug. (H14)

**Q35. A certificate renewal worked, but some users still get the old certificate. Why?**  
Some servers did not reload, some edge locations have their own copies, a long-lived connection is still using the old session, or a load balancer in front holds its own certificate.  
Check each serving location's certificate from outside. (H16)

### Design

**Q36. Design TLS for a multi-region API in two minutes.**  
Anycast edges terminate TLS 1.3 with HTTP/3, HTTP/2 and HTTP/1.1; public certificates from ACME with two CAs and CAA;  
warm HTTP/2 over TLS from edge to regions;  
mTLS everywhere inside with short-lived workload certificates;  
HSTS preload; shared, rotated ticket keys; 0-RTT off for writes;  
per-request failover for safe requests; timeouts ordered outside in; request IDs from the edge. (21.03)

**Q37. Where do you terminate TLS for a payment API, and why not at the service?**  
At the edge, for latency and for central policy (versions, ciphers, certificates), with re-encryption and mTLS behind it, so that no hop is plaintext.  
Terminating only at the service gives up the edge's latency benefits and its ability to route by request. (21.03 decisions 02 and 04)

**Q38. How do you rotate an internal root CA without downtime?**  
Add the new root to every trust bundle first, wait until every client has it, issue new certificates from the new root,  
wait out the longest certificate lifetime, then remove the old root. (21.03 decision 04)

### Interview angle

- Answer with the mechanism first, then the trade-off, then one consequence for design; a list of acronyms without consequences reads as memorised.
- Cite numbers where they exist: round trips per handshake, alert codes, the initial window, certificate lifetimes. They show that the knowledge came from looking, not reading.
- When a question is open ("the site is slow", "the site is down"), answer with a method: locate the layer, read both sides' evidence, then fix.

---

## 21.05 The story: the certificate that expired on the inside

A company runs the API of 21.03, but before it had that design: one public certificate renewed by ACME at the edge, internal certificates issued by hand, GeoDNS across two regions, and default timeouts everywhere.  
This is the year in which each layer failed once, and what each failure taught.

### Chapter 01: the 3 a.m. 502s

At 02:58 every API call began returning 502.  
The on-call engineer opened the API in a browser, saw a valid padlock and a certificate good for two more months, and spent 40 minutes on the backends, which were healthy and idle.  

The edge's error log had the answer from the first second: its TLS handshakes to the ledger service failed because the ledger's internal certificate,  
issued by hand a year earlier, had expired (from memory, Go's wording is "x509: certificate has expired or is not yet valid").  

The user's TLS ended at the edge and was fine; the failing TLS was a hop the user never sees, and it reached them as a bare 502 (21.02, the HTTP rows).  
The fix was an internal issuer with 24-hour certificates rotated by an agent, and an alert on 502s grouped by the edge's error message.

### Chapter 02: the failover that took an hour

In spring the EU region lost its datastore. Health checks removed the region from GeoDNS within a minute, but the record's TTL was 3600 seconds,  
many resolvers had just cached it, and some mobile clients held connections open for far longer.  
Errors tailed off over more than an hour. The team moved users onto an anycast edge whose address never changes,  
so failover between regions became a decision the edge makes per request (21.03, decisions 01 and 09).

### Chapter 03: the office where nothing loaded

The mobile team enabled HTTP/3 in their HTTP client and, to measure it cleanly, turned off the TCP fallback in one release. Users on several corporate networks,  
whose firewalls drop UDP to port 443, saw every request hang until a timeout: the signature of 21.02's dropped SYN, one layer over.  

Browsers never had the problem, because they fall back to TCP when QUIC does not answer (H19).  
The release was rolled back; HTTP/3 is now offered only with TCP fallback (21.03, decision 03).

### Chapter 04: the status page that HSTS broke

Security asked for HSTS preload. The team added `includeSubDomains; preload` to the apex domain and submitted it.  
A week later the status page, hosted by a third party at `status.` under the same domain and served only over http, stopped loading in every browser: the browsers rewrote it to https,  
the provider had no certificate for that name, and with HSTS the certificate error could not be clicked through. Removal from the preload list takes months to reach users (from memory).  

The status page moved to a provider that serves https; the lesson was to inventory every subdomain before `includeSubDomains`, and to raise `max-age` in steps (21.03, decision 08).

### Chapter 05: the duplicate payout instructions

A partner reported that some payout instructions had been executed twice.  
The edge waited 10 seconds for response headers, the ledger service allowed itself 30 seconds, and the partner's SDK retried every 5xx.  
During a slow database hour, requests taking 12 seconds got a 504 from the edge while the ledger kept working and committed; the SDK retried and the ledger committed again.  
The 504 meant "no answer yet", not "not done" (21.02).  
The fix had three parts: timeouts ordered from the outside in (21.03, decision 10), an idempotency key required on every write (R-track material), and an SDK that retries writes only with that key.

### Where it would have gone wrong

| If the team had...                                 | What breaks                                                    | What catches it                                           |
| -------------------------------------------------- | -------------------------------------------------------------- | --------------------------------------------------------- |
| Renewed internal certificates by hand              | Every request through the edge returns 502 (Chapter 01)        | Edge error log; mTLS probes against each backend (Lab 04) |
| Checked only the certificate the browser sees      | The failing hop is invisible from outside (Chapter 01)         | Per-hop probes; 502s grouped by the edge's error (Lab 03) |
| Relied on DNS TTLs for regional failover           | Errors for as long as caches and connections live (Chapter 02) | Failover drills; per-request failover at the edge         |
| Shipped HTTP/3 without a TCP fallback              | Hangs on networks that drop UDP (Chapter 03)                   | Testing with UDP 443 blocked, as Lab 03 blocks TCP 8446   |
| Turned on `includeSubDomains` without an inventory | A subdomain without https becomes unreachable (Chapter 04)     | Subdomain inventory; Chromium's HSTS behaviour (Lab 02)   |
| Let the edge time out before the backend           | 504s for work that completes, duplicated by retries            | Ordered timeouts; the 504 case of Lab 03                  |

### A review checklist for an HTTPS architecture

- [ ] Every hop is listed with its protocol, where TLS ends, which CA signs its certificate, and how that certificate is renewed.
- [ ] No certificate anywhere is renewed by a person; expiry is also monitored from outside.
- [ ] Public certificates come from two ACME CAs named in CAA records; internal certificates are short-lived and issued automatically.
- [ ] The edge is reached through a stable address (anycast) and fails over per request; DNS TTLs are not the failover mechanism.
- [ ] HTTP/3 is offered with TCP fallback, and the load balancer in front of QUIC routes by Connection ID.
- [ ] HSTS is rolled out with a subdomain inventory and rising `max-age`; API hosts refuse plain http.
- [ ] Timeouts shrink from the outside in; non-idempotent requests are retried only with an idempotency key.
- [ ] A request ID is minted at the edge and logged by every hop; dashboards show TLS failures by alert code and 502s by cause.
- [ ] A synthetic probe runs the full trace from each region and reports the failing layer.

---

## 21.06 Labs: a narrated trace in Java, Chromium's view, a failure matrix, mTLS and ACME

Every transcript in 21.01 to 21.03 comes from these labs, frozen in `out/` by one script, `run-all.sh`.  
The labs need Linux and root: the DNS server binds port 53, Lab 04's edge binds 443, Lab 03 adds an `iptables` rule, `tcpdump` captures on `lo`, and Lab 04 adds one line to `/etc/hosts`.  
The script undoes all of that on exit.

### Lab 00: setup, the programs, and two traps

Packages (Ubuntu 24.04 names; Caddy 2.6.2 is the Ubuntu package):

```bash
sudo apt-get install -y openjdk-21-jdk-headless caddy openssl curl tcpdump tshark bind9-dnsutils iptables libnss3-tools faketime nodejs npm
npm install playwright && npx playwright install chromium        # Chromium for Lab 02 and Lab 03
curl https://sh.rustup.rs -sSf | sh                               # Rust; the labs used rustc 1.97
```

Folder layout:

```text
h21/
  make-cert.sh        two lab CAs and four certificates, in try/pki/
  srv.sh              start and stop lab servers, with logs and pid files in try/
  run-all.sh          runs Labs 01 to 04 and writes out/
  browser.js          Chromium driven by Playwright, with its own trust store
  accesslog.py        Caddy's access log, one line per request
  errorlog.py         Caddy's error log, one line per error
  java/Trace.java     the narrated client, and the stub DNS server
  rust/               Cargo.toml, src/lib.rs, src/bin/backend.rs, src/bin/probe.rs
  caddy/              Caddyfile (the edge), acme-ca.Caddyfile, acme-edge.Caddyfile (Lab 04)
  try/                generated: certificates, logs, captures, Chromium's home
  out/                the transcripts this module quotes
```

Build and run:

```bash
cd h21/rust && cargo build --release && cd ..
sudo ./run-all.sh                     # about one minute; out/ holds the transcripts
```

**Trap 01: Caddy installs its own root CA into the machine's trust stores.**  
Caddy's internal CA (used by `acme_server` and by `tls internal`) adds its root certificate to the system store, the NSS database and Java's `cacerts` on first use, unless told not to.  
While building these labs it did exactly that, twice, and the roots had to be removed by hand (`caddy untrust`, then the files under `/usr/local/share/ca-certificates/`, `update-ca-certificates --fresh`, `certutil -D` and `keytool -delete`).  
Both Lab 04 Caddyfiles therefore set `skip_install_trust`. The edge's own Caddyfile uses certificate files and no internal CA.

**Trap 02: proxy environment variables.**  
Caddy (a Go program), curl and Chromium honour `HTTPS_PROXY`.  
On a machine that sets one, requests to the lab's names go to the proxy and fail.  
`run-all.sh` removes the variables for each local command only (`env -u HTTPS_PROXY ...` and `curl --noproxy '*'`), never globally.

`make-cert.sh` creates the two CAs and the certificates.  
The expired certificate is made by running `openssl x509` under `faketime` with a date in January 2025, so it is a normal certificate whose validity simply ended:

```bash
#!/usr/bin/env bash
# Two private CAs, as a real deployment has: a "public" one that browsers would trust (here: trusted by our clients only),
# and an internal one for mTLS between the edge and the backends.   output: try/pki/
#   site.pem      www.shop.test and api.shop.test, signed by the public CA       (what the edge presents to users)
#   expired.pem   www.shop.test, valid only in January 2025                      (Lab 03: an expired certificate)
#   backend.pem   backend.internal, signed by the internal CA                    (what each backend presents to the edge)
#   edge-client.pem  CN=edge, clientAuth, signed by the internal CA              (what the edge presents to the backends)
set -e; d=$(cd "$(dirname "$0")" && pwd)/try/pki; mkdir -p "$d"; cd "$d"
ca() { openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout $1.key -out $1.pem -days 365 -subj "/CN=$2" \
         -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign 2>/dev/null; }
leaf() { # name, CA, subject, extensions, [faketime date]
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout $1.key -out $1.csr -subj "$3" 2>/dev/null
  printf "$4\nbasicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature\n" > $1.ext
  ${5:+faketime "$5"} openssl x509 -req -in $1.csr -CA $2.pem -CAkey $2.key -CAcreateserial -out $1.pem -days 30 -extfile $1.ext 2>/dev/null
  openssl pkcs8 -topk8 -nocrypt -in $1.key -out $1.p8 && mv $1.p8 $1.key; rm -f $1.csr $1.ext; }
ca public-ca "H21 Public Root CA"
ca internal-ca "H21 Internal mTLS CA"
leaf site public-ca "/CN=www.shop.test" "subjectAltName=DNS:www.shop.test,DNS:api.shop.test\nextendedKeyUsage=serverAuth"
leaf expired public-ca "/CN=www.shop.test" "subjectAltName=DNS:www.shop.test\nextendedKeyUsage=serverAuth" "2025-01-01 00:00:00"
leaf backend internal-ca "/CN=backend.internal" "subjectAltName=DNS:backend.internal\nextendedKeyUsage=serverAuth"
leaf edge-client internal-ca "/CN=edge" "extendedKeyUsage=clientAuth"
for c in site expired backend edge-client; do printf '%-16s ' $c.pem; openssl x509 -in $c.pem -noout -subject -issuer -enddate | tr '\n' ' '; echo; done
```

`srv.sh`, H18's helper, unchanged:

```bash
#!/usr/bin/env bash
# Starts or stops lab servers.   usage: srv.sh start NAME command args...   |   srv.sh stop [NAME]
# The log goes to try/NAME.log and the pid to try/NAME.pid; start returns when the log shows "listening", or when PORT (an environment variable) accepts a connection.
here=$(cd "$(dirname "$0")" && pwd); mkdir -p "$here/try"
case "$1" in
  start) name=$2; shift 2; : > "$here/try/$name.log"
         ( cd "$here" && exec "$@" ) > "$here/try/$name.log" 2>&1 &
         echo $! > "$here/try/$name.pid"
         for _ in $(seq 100); do { grep -q listening "$here/try/$name.log" || { [ -n "$PORT" ] && (echo > "/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; }; } && exit 0; sleep 0.1; done
         echo "server $name did not start" >&2; cat "$here/try/$name.log" >&2; exit 1 ;;
  stop)  for f in "$here"/try/${2:-*}.pid; do [ -f "$f" ] || continue; pid=$(cat "$f"); kill "$pid" 2>/dev/null
           for _ in $(seq 60); do grep -qs "State:.*[RSD]" /proc/"$pid"/status || break; sleep 0.1; done; rm -f "$f"; done; exit 0 ;;   # a zombie counts as gone
esac
```

`Trace.java`, the narrated client.  
It parses the URL, applies a one-entry HSTS preload list, asks the lab DNS server for the HTTPS, A and AAAA records with hand-built DNS packets, connects with `TCP_NODELAY`,  
runs TLS with SNI, name checking and ALPN through JSSE, and writes HTTP/1.1 by hand so that each step can be narrated.  
Run with `dns` it is the stub DNS server:

```java
// H21: "type a URL and press Enter", narrated layer by layer, with plain JDK 21. Every step prints what it did, or where it failed.
// usage: java Trace.java dns                         a stub authoritative DNS server for shop.test on 127.0.0.54:53
//        java Trace.java URL [tls=TLSv1.3] [ca=try/pki/public-ca.pem] [requests=2] [timeout=3000]
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.*;
import java.util.*;
import javax.net.ssl.*;

public class Trace {
    static final Map<String, String> ARGS = new HashMap<>();
    static String arg(String k, String d) { return ARGS.getOrDefault(k, d); }
    static final long T0 = System.nanoTime();
    static void step(String layer, String text) { System.out.printf("%7.1f ms  %-6s %s%n", (System.nanoTime() - T0) / 1e6, layer, text); }
    static final String DNS = "127.0.0.54";

    public static void main(String[] a) throws Exception {
        for (int i = 1; i < a.length; i++) { String[] kv = a[i].split("=", 2); ARGS.put(kv[0], kv[1]); }
        if (a[0].equals("dns")) { dnsServer(); return; }
        try { trace(a[0]); }
        catch (Failed f) { step("STOP", f.getMessage()); }
    }

    static class Failed extends Exception { Failed(String layer, String what) { super("FAILED at the " + layer + " layer: " + what); } }

    // ---- 01. URL, 02. HSTS ---------------------------------------------------------------------------------------------
    static final Map<String, Boolean> HSTS_PRELOAD = Map.of("shop.test", true);    // host -> includeSubDomains, as a browser ships it

    static void trace(String typed) throws Exception {
        URI u = new URI(typed);
        String host = IDN.toASCII(u.getHost()).toLowerCase(Locale.ROOT);
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        int port = u.getPort() != -1 ? u.getPort() : scheme.equals("https") ? 443 : 80;
        String target = (u.getRawPath().isEmpty() ? "/" : u.getRawPath()) + (u.getRawQuery() != null ? "?" + u.getRawQuery() : "");
        step("URL", "scheme " + scheme + ", host " + host + ", port " + port + ", request target " + target
                + (u.getRawFragment() != null ? ", fragment #" + u.getRawFragment() + " (stays in the browser, never sent)" : ""));
        if (scheme.equals("http")) {
            String match = null;
            for (String h = host; h.contains("."); h = h.substring(h.indexOf('.') + 1))
                if (HSTS_PRELOAD.containsKey(h) && (h.equals(host) || HSTS_PRELOAD.get(h))) { match = h; break; }
            if (match == null) throw new Failed("URL", "plain http with no HSTS entry: this trace only follows https");
            scheme = "https";
            if (port == 80) port = 443;
            step("HSTS", "preloaded entry for " + match + " (includeSubDomains): rewrite to https://" + host + ":" + port + target + " before any packet is sent");
        } else step("HSTS", "already https, nothing to rewrite");

        // ---- 03. DNS: the HTTPS record (RFC 9460) and the address, from the resolver ---------------------------------
        String svcName = port == 443 ? host : "_" + port + "._https." + host;           // port-prefix naming for other ports
        List<String> https = dns(svcName, 65);
        step("DNS", "HTTPS " + svcName + " -> " + (https.isEmpty() ? "no record (NXDOMAIN or NODATA): nothing learned, so TCP, and ALPN decides the protocol" : String.join(" | ", https)));
        List<String> a = dns(host, 1);
        dns(host, 28);
        InetAddress ip = InetAddress.getByName(a.get(0));

        // ---- 04. TCP ------------------------------------------------------------------------------------------------
        Socket tcp = new Socket();
        tcp.setTcpNoDelay(true);
        try { tcp.connect(new InetSocketAddress(ip, port), Integer.parseInt(arg("timeout", "3000"))); }
        catch (ConnectException e) { throw new Failed("TCP", e.getMessage() + ": the SYN was answered with a RST, nothing listens on " + ip.getHostAddress() + ":" + port); }
        catch (SocketTimeoutException e) { throw new Failed("TCP", "no SYN-ACK within " + arg("timeout", "3000") + " ms: dropped by a firewall, or the host is down"); }
        step("TCP", "connected " + tcp.getLocalSocketAddress() + " -> " + tcp.getRemoteSocketAddress() + " (SYN, SYN-ACK, ACK)");

        // ---- 05. TLS: handshake, certificate validation, ALPN --------------------------------------------------------
        SSLSocket s = (SSLSocket) context().getSocketFactory().createSocket(tcp, host, port, true);
        SSLParameters p = s.getSSLParameters();
        p.setProtocols(new String[] {arg("tls", "TLSv1.3")});
        p.setServerNames(List.of(new SNIHostName(host)));                                   // SNI: which site, in the ClientHello
        p.setEndpointIdentificationAlgorithm("HTTPS");                                      // check the name, RFC 2818 / 6125
        p.setApplicationProtocols(new String[] {"http/1.1"});                               // ALPN: this client speaks HTTP/1.1 only
        s.setSSLParameters(p);
        step("TLS", "ClientHello: " + arg("tls", "TLSv1.3") + ", SNI " + host + ", ALPN [http/1.1]");
        try { s.startHandshake(); }
        catch (SSLHandshakeException e) {
            Throwable root = e; while (root.getCause() != null) root = root.getCause();
            throw new Failed("TLS", e.getMessage() + (root != e ? "  [root cause: " + root.getClass().getSimpleName() + ": " + root.getMessage() + "]" : ""));
        }
        SSLSession ss = s.getSession();
        step("TLS", "handshake done: " + ss.getProtocol() + ", " + ss.getCipherSuite() + ", ALPN chose " + s.getApplicationProtocol());
        for (java.security.cert.Certificate c : ss.getPeerCertificates()) {
            X509Certificate x = (X509Certificate) c;
            step("CERT", x.getSubjectX500Principal().getName() + ", issued by " + x.getIssuerX500Principal().getName() + ", valid until " + x.getNotAfter().toInstant());
        }
        step("CERT", "chain verified to a trusted root (PKIX), dates checked, name " + host + " matched a subjectAltName");

        // ---- 06. HTTP, 07. reuse --------------------------------------------------------------------------------------
        for (int i = 1; i <= Integer.parseInt(arg("requests", "2")); i++) {
            String req = "GET " + target + " HTTP/1.1\r\nhost: " + host + (port == 443 ? "" : ":" + port) + "\r\nuser-agent: Trace.java\r\naccept: */*\r\n\r\n";
            s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
            step("HTTP", (i == 1 ? "" : "same connection, no new handshake: ") + "GET " + target + " HTTP/1.1, " + req.length() + " bytes, encrypted in TLS records");
            response(s.getInputStream());
        }
        s.close();
        step("TCP", "done: close_notify sent, socket closed");
    }

    static void response(InputStream in) throws IOException {
        String status = line(in);
        if (status == null) throw new IOException("connection closed before a response");
        Map<String, String> h = new LinkedHashMap<>();
        for (String l; !(l = line(in)).isEmpty(); ) { int i = l.indexOf(':'); h.put(l.substring(0, i).toLowerCase(), l.substring(i + 1).trim()); }
        byte[] body;
        if ("chunked".equalsIgnoreCase(h.get("transfer-encoding"))) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (int n; (n = Integer.parseInt(line(in).split(";")[0], 16)) > 0; line(in)) b.write(in.readNBytes(n));
            line(in);
            body = b.toByteArray();
        } else body = in.readNBytes(Integer.parseInt(h.getOrDefault("content-length", "0")));
        step("HTTP", status + ", " + body.length + " body bytes: " + new String(body, StandardCharsets.UTF_8).trim());
        for (String k : List.of("server", "x-backend", "x-backend-saw", "alt-svc", "strict-transport-security"))
            if (h.containsKey(k)) step("", "  " + k + ": " + h.get(k));
    }

    static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) { if (c < 0) return b.length() == 0 ? null : b.toString(); if (c != '\r') b.append((char) c); }
        return b.toString();
    }

    static SSLContext context() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        try (InputStream in = new FileInputStream(arg("ca", "try/pki/public-ca.pem"))) {
            ks.setCertificateEntry("root", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    // ---- DNS client: one question, RFC 1035 wire format, answers decoded for A, AAAA and HTTPS ---------------------------
    static List<String> dns(String name, int type) throws Exception {
        String t = type == 1 ? "A" : type == 28 ? "AAAA" : "HTTPS";
        ByteBuffer q = ByteBuffer.allocate(512).putShort((short) (0x1000 + type)).putShort((short) 0x0100).putShort((short) 1).putShort((short) 0).putInt(0);
        writeName(q, name);
        q.putShort((short) type).putShort((short) 1);
        byte[] r = new byte[512];
        try (DatagramSocket u = new DatagramSocket()) {
            u.setSoTimeout(2000);
            u.send(new DatagramPacket(q.array(), q.position(), new InetSocketAddress(DNS, 53)));
            u.receive(new DatagramPacket(r, r.length));
        } catch (SocketTimeoutException e) { throw new Failed("DNS", "no answer from the resolver " + DNS + " within 2 s"); }
        ByteBuffer b = ByteBuffer.wrap(r);
        int rcode = b.getShort(2) & 0xf, answers = b.getShort(6);
        if (rcode == 3 && type == 65) return List.of();                                // no HTTPS record: not an error, carry on
        if (rcode == 3) throw new Failed("DNS", t + " " + name + ": rcode 3, NXDOMAIN: the name does not exist (a browser shows ERR_NAME_NOT_RESOLVED)");
        if (rcode != 0) throw new Failed("DNS", t + " " + name + ": rcode " + rcode);
        b.position(12); readName(b); b.position(b.position() + 4);
        List<String> out = new ArrayList<>();
        int lastTtl = 0;
        for (int i = 0; i < answers; i++) {
            readName(b);
            int rtype = b.getShort(), ttl = b.getInt(b.position() + 2), len = b.getShort(b.position() + 6) & 0xffff;
            b.position(b.position() + 8);
            int end = b.position() + len;
            lastTtl = ttl;
            if (rtype == 1) out.add(String.format("%d.%d.%d.%d", r[b.position()] & 255, r[b.position() + 1] & 255, r[b.position() + 2] & 255, r[b.position() + 3] & 255));
            if (rtype == 65) {
                StringBuilder sb = new StringBuilder("priority " + b.getShort() + ", target \"" + readName(b) + "\"");
                while (b.position() < end) {
                    int key = b.getShort() & 0xffff, vlen = b.getShort() & 0xffff, vend = b.position() + vlen;
                    if (key == 1) { List<String> alpn = new ArrayList<>(); while (b.position() < vend) { byte[] s = new byte[b.get()]; b.get(s); alpn.add(new String(s)); } sb.append(", alpn=").append(String.join(",", alpn)); }
                    else if (key == 4) sb.append(String.format(", ipv4hint=%d.%d.%d.%d", b.get() & 255, b.get() & 255, b.get() & 255, b.get() & 255));
                    else sb.append(", key").append(key);
                    b.position(vend);
                }
                out.add(sb + ", TTL " + ttl);
            }
            b.position(end);
        }
        if (type != 65) step("DNS", t + " " + name + " -> " + (out.isEmpty() ? "no " + t + " record (NODATA)" : String.join(", ", out) + ", TTL " + lastTtl));
        if (type == 1 && out.isEmpty()) throw new Failed("DNS", "no address for " + name);
        return out;
    }

    static void writeName(ByteBuffer b, String name) {
        for (String l : name.split("\\.")) { if (l.isEmpty()) continue; b.put((byte) l.length()).put(l.getBytes(StandardCharsets.US_ASCII)); }
        b.put((byte) 0);
    }

    static String readName(ByteBuffer b) {
        StringBuilder sb = new StringBuilder();
        int jumpBack = -1;
        for (int len; (len = b.get() & 255) != 0; ) {
            if ((len & 0xc0) == 0xc0) { int to = ((len & 0x3f) << 8) | (b.get() & 255); if (jumpBack < 0) jumpBack = b.position(); b.position(to); continue; }
            byte[] l = new byte[len]; b.get(l); sb.append(new String(l, StandardCharsets.US_ASCII)).append('.');
        }
        if (jumpBack >= 0) b.position(jumpBack);
        return sb.length() == 0 ? "." : sb.toString();
    }

    // ---- DNS server: the authoritative answers for shop.test (a resolver would normally fetch and cache these) -----------
    static void dnsServer() throws Exception {
        try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(DNS, 53))) {
            System.out.println("listening: DNS for shop.test on " + DNS + ":53 (www, api: A 127.0.0.1; _8443._https.www: HTTPS alpn=h3,h2; anything else: NXDOMAIN)");
            byte[] buf = new byte[512];
            while (true) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                ByteBuffer q = ByteBuffer.wrap(buf, 0, p.getLength());
                q.position(12);
                String name = readName(q).toLowerCase(Locale.ROOT);
                int type = q.getShort() & 0xffff;
                int qend = q.position() + 2;
                ByteBuffer r = ByteBuffer.allocate(512).put(buf, 0, qend);
                boolean exists = Set.of("www.shop.test.", "api.shop.test.", "_8443._https.www.shop.test.").contains(name);
                r.putShort(2, (short) (exists ? 0x8400 : 0x8403));                  // QR, AA; rcode 0 or 3 (NXDOMAIN)
                int n = 0;
                if (exists && type == 1 && !name.startsWith("_")) { r.putShort((short) 0xc00c).putShort((short) 1).putShort((short) 1).putInt(300).putShort((short) 4).put(new byte[] {127, 0, 0, 1}); n++; }
                if (exists && type == 65 && name.startsWith("_8443")) {
                    ByteBuffer rd = ByteBuffer.allocate(64).putShort((short) 1).put((byte) 0)             // priority 1, target "."
                        .putShort((short) 1).putShort((short) 6).put((byte) 2).put("h3".getBytes()).put((byte) 2).put("h2".getBytes())
                        .putShort((short) 4).putShort((short) 4).put(new byte[] {127, 0, 0, 1});          // alpn=h3,h2 ipv4hint
                    r.putShort((short) 0xc00c).putShort((short) 65).putShort((short) 1).putInt(300).putShort((short) rd.position()).put(rd.array(), 0, rd.position()); n++;
                }
                r.putShort(6, (short) n).putShort(8, (short) 0).putShort(10, (short) 0);   // answers; no authority or additional records
                s.send(new DatagramPacket(r.array(), r.position(), p.getSocketAddress()));
                System.out.printf("dns: %s %s -> %s, %d answer(s)%n", type == 1 ? "A" : type == 28 ? "AAAA" : type == 65 ? "HTTPS" : "type " + type, name, exists ? "NOERROR" : "NXDOMAIN", n);
            }
        }
    }
}
```

The Rust crate. `Cargo.toml` and the shared helpers; `provider()` selects the `ring` crypto provider, which `rustls` 0.23.48 marks deprecated because it has no post-quantum key exchange:

```toml
[package]
name = "h21"
version = "0.1.0"
edition = "2021"

[dependencies]
rustls = { version = "0.23", default-features = false, features = ["ring", "std", "logging", "tls12"] }
tokio = { version = "1", features = ["full"] }
tokio-rustls = { version = "0.26", default-features = false, features = ["ring"] }
hyper = { version = "1", features = ["server", "http1", "http2"] }
hyper-util = { version = "0.1", features = ["tokio", "server-auto", "http1", "http2"] }
http = "1"
http-body-util = "0.1"
bytes = "1"
```

```rust
// Shared by the H21 programs: key=value arguments and PEM loading.
use rustls::pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer};

pub fn arg(key: &str, default: &str) -> String {
    std::env::args().skip(1).find_map(|a| a.strip_prefix(&format!("{key}=")).map(str::to_string)).unwrap_or(default.to_string())
}

pub fn certs(path: &str) -> Vec<CertificateDer<'static>> { CertificateDer::pem_file_iter(path).unwrap().map(|c| c.unwrap()).collect() }
pub fn key(path: &str) -> PrivateKeyDer<'static> { PrivateKeyDer::from_pem_file(path).unwrap() }

pub fn roots(path: &str) -> rustls::RootCertStore {
    let mut r = rustls::RootCertStore::empty();
    for c in certs(path) { r.add(c).unwrap(); }
    r
}

/// The subject CN of a DER certificate. The issuer's CN comes first in the encoding, the subject's last, so take the last
/// OID 2.5.4.3 (06 03 55 04 03) and the string after it. Enough for lab certificates; use a real X.509 parser elsewhere.
pub fn subject_cn(der: &[u8]) -> String {
    let at = der.windows(5).rposition(|w| w == [0x06, 0x03, 0x55, 0x04, 0x03]).map(|i| i + 5);
    at.map(|i| String::from_utf8_lossy(&der[i + 2..i + 2 + der[i + 1] as usize]).to_string()).unwrap_or("?".into())
}

/// The `ring` crypto provider. This rustls version marks it deprecated because it has no post-quantum key exchange;
/// for these labs (classical X25519 and P-256) it is enough, and it avoids building aws-lc-rs.
#[allow(deprecated)]
pub fn provider() -> std::sync::Arc<rustls::crypto::CryptoProvider> { std::sync::Arc::new(rustls::crypto::ring::default_provider()) }
```

The backend: TLS 1.3 only, a client certificate from the internal CA required, HTTP/2 or HTTP/1.1 chosen by ALPN, and a response that says who answered and who asked:

```rust
// One application backend behind the edge: HTTP/2 or HTTP/1.1 over TLS 1.3, and it accepts only clients that present a
// certificate from the internal CA (mTLS). usage: backend [name=backend-1] [port=9001] [pki=try/pki]
// GET /slow/MS waits MS ms first. Every response says which backend answered and who the TLS client was.
use std::{convert::Infallible, sync::Arc, time::Duration};
use bytes::Bytes;
use h21::*;
use http_body_util::Full;

#[tokio::main]
async fn main() {
    let (name, port, pki) = (arg("name", "backend-1"), arg("port", "9001"), arg("pki", "try/pki"));
    let verifier = rustls::server::WebPkiClientVerifier::builder_with_provider(
        Arc::new(roots(&format!("{pki}/internal-ca.pem"))), provider()).build().unwrap();
    let mut tls = rustls::ServerConfig::builder_with_provider(provider())
        .with_protocol_versions(&[&rustls::version::TLS13]).unwrap()
        .with_client_cert_verifier(verifier)
        .with_single_cert(certs(&format!("{pki}/backend.pem")), key(&format!("{pki}/backend.key"))).unwrap();
    tls.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
    let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(tls));
    let listener = tokio::net::TcpListener::bind(format!("127.0.0.1:{port}")).await.unwrap();
    println!("{name}: listening on 127.0.0.1:{port}, TLS 1.3 only, client certificate from the internal CA required");
    loop {
        let (tcp, peer) = listener.accept().await.unwrap();
        tcp.set_nodelay(true).unwrap();
        let (acceptor, name) = (acceptor.clone(), name.clone());
        tokio::spawn(async move {
            let tls = match acceptor.accept(tcp).await {
                Ok(t) => t,
                Err(e) => { println!("{name}: TLS handshake with {peer} failed: {e}"); return; }
            };
            let client = tls.get_ref().1.peer_certificates().map(|c| subject_cn(&c[0])).unwrap_or("?".into());
            let svc = hyper::service::service_fn(move |req: http::Request<hyper::body::Incoming>| {
                let (name, client) = (name.clone(), client.clone());
                async move {
                    if let Some(ms) = req.uri().path().strip_prefix("/slow/").and_then(|m| m.parse().ok()) {
                        tokio::time::sleep(Duration::from_millis(ms)).await;
                    }
                    let h = |k: &str| req.headers().get(k).and_then(|v| v.to_str().ok()).unwrap_or("-").to_string();
                    println!("{name}: {} {} {:?} from TLS client CN={client}, x-forwarded-for={}, x-request-id={}",
                             req.method(), req.uri().path(), req.version(), h("x-forwarded-for"), h("x-request-id"));
                    Ok::<_, Infallible>(http::Response::builder().header("content-type", "text/plain").header("x-backend", &name)
                        .header("x-backend-saw", format!("{:?} from CN={client}", req.version()))
                        .body(Full::new(Bytes::from(format!("hello from {name}\n")))).unwrap())
                }
            });
            let _ = hyper_util::server::conn::auto::Builder::new(hyper_util::rt::TokioExecutor::new())
                .serve_connection(hyper_util::rt::TokioIo::new(tls), svc).await;
        });
    }
}
```

The probe: one connection, layer by layer, with each failure classified:

```rust
// Connects to one address the way a client does, layer by layer, and says at which layer it failed and why.
// usage: probe addr=127.0.0.1:8443 [sni=www.shop.test] [ca=try/pki/public-ca.pem] [client=edge-client] [tls=13|12] [path=/]
//   client=NAME presents try/pki/NAME.pem and NAME.key as a client certificate (mTLS); tls=12 offers TLS 1.2 only
use std::{io::{ErrorKind, Read, Write}, net::{SocketAddr, TcpStream}, sync::Arc, time::{Duration, Instant}};
use h21::*;
use rustls::pki_types::ServerName;

fn main() {
    let addr: SocketAddr = arg("addr", "127.0.0.1:8443").parse().unwrap();
    let (sni, ca, path) = (arg("sni", "www.shop.test"), arg("ca", "try/pki/public-ca.pem"), arg("path", "/"));
    let t = Instant::now();
    let ms = || t.elapsed().as_secs_f64() * 1000.0;
    // 1. TCP
    let tcp = match TcpStream::connect_timeout(&addr, Duration::from_secs(3)) {
        Ok(s) => { println!("{:7.1} ms  TCP: connected to {addr}", ms()); s }
        Err(e) => {
            let why = match e.kind() {
                ErrorKind::ConnectionRefused => "the host answered the SYN with a RST: nothing listens on that port",
                ErrorKind::TimedOut | ErrorKind::WouldBlock => "no answer to the SYN within 3 s: a firewall dropped it, or the host is unreachable",
                _ => "other socket error",
            };
            println!("{:7.1} ms  TCP FAILED: {e}  ->  {why}", ms());
            return;
        }
    };
    tcp.set_nodelay(true).unwrap();
    // 2. TLS
    let versions: &[&rustls::SupportedProtocolVersion] = if arg("tls", "13") == "12" { &[&rustls::version::TLS12] } else { &[&rustls::version::TLS13] };
    let builder = rustls::ClientConfig::builder_with_provider(provider())
        .with_protocol_versions(versions).unwrap().with_root_certificates(roots(&ca));
    let mut cfg = match arg("client", "").as_str() {
        "" => builder.with_no_client_auth(),
        n => builder.with_client_auth_cert(certs(&format!("try/pki/{n}.pem")), key(&format!("try/pki/{n}.key"))).unwrap(),
    };
    cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
    let conn = rustls::ClientConnection::new(Arc::new(cfg), ServerName::try_from(sni.clone()).unwrap()).unwrap();
    let mut tls = rustls::StreamOwned::new(conn, tcp);
    let request = format!("GET {path} HTTP/1.1\r\nhost: {sni}\r\nconnection: close\r\n\r\n");
    // rustls finishes the handshake on the first write and read; in TLS 1.3 a rejected client certificate shows up only
    // when the server's alert arrives, after the client already believes the handshake is done.
    let mut resp = Vec::new();
    let r = tls.write_all(request.as_bytes()).and_then(|_| tls.read_to_end(&mut resp));
    let c = &tls.conn;
    if let (Some(v), Some(cs)) = (c.protocol_version(), c.negotiated_cipher_suite()) {
        println!("{:7.1} ms  TLS: {:?}, {:?}, ALPN {}{}", ms(), v, cs.suite(),
                 c.alpn_protocol().map(|a| String::from_utf8_lossy(a).to_string()).unwrap_or("none".into()),
                 c.peer_certificates().map(|p| format!(", server certificate CN={}", subject_cn(&p[0]))).unwrap_or_default());
    }
    if let Err(e) = r {
        let inner = e.get_ref().and_then(|i| i.downcast_ref::<rustls::Error>()).cloned();
        let why = match &inner {
            Some(rustls::Error::AlertReceived(a)) => format!("the server sent the TLS alert {a:?} and closed"),
            Some(rustls::Error::InvalidCertificate(_)) => "the server's certificate is not acceptable; this client sends an alert and closes".into(),
            Some(rustls::Error::PeerIncompatible(p)) => format!("no common protocol version or algorithm ({p:?})"),
            Some(other) => format!("{other:?}"),
            None if e.kind() == ErrorKind::ConnectionReset => "the server reset the connection".into(),
            None => format!("{e}"),
        };
        println!("{:7.1} ms  {} FAILED: {e}  ->  {why}", ms(), if c.is_handshaking() { "TLS handshake" } else { "TLS (after the handshake)" });
        return;
    }
    // 3. HTTP
    let text = String::from_utf8_lossy(&resp);
    let status = text.lines().next().unwrap_or("");
    println!("{:7.1} ms  HTTP: {status}, {} bytes in all", ms(), resp.len());
    for l in text.lines().skip(1).take_while(|l| !l.is_empty()) {
        let k = l.split(':').next().unwrap_or("").to_lowercase();
        if ["x-backend", "x-backend-saw", "server", "via", "alt-svc", "strict-transport-security"].contains(&k.as_str()) { println!("            {l}"); }
    }
}
```

The edge's Caddyfile. `transport http` configures the connection to the backends: the client certificate, the CA to check the backends against, the name to send in SNI and check in their certificate, HTTP/2, and the 2-second wait for response headers that produces Lab 03's 504:

```caddyfile
# The edge: TLS for users (HTTP/1.1, HTTP/2, HTTP/3 on 8443), HSTS, and a load balancer over two backends reached with mTLS
# and HTTP/2. Paths are relative to h21/, where Caddy is started.
{
    admin off
    auto_https off
    servers {
        protocols h1 h2 h3
    }
}

https://www.shop.test:8443, https://api.shop.test:8443 {
    tls try/pki/site.pem try/pki/site.key
    header Strict-Transport-Security "max-age=31536000; includeSubDomains"
    log {
        output file try/edge-access.log
    }
    reverse_proxy 127.0.0.1:9001 127.0.0.1:9002 {
        lb_policy round_robin
        header_up X-Request-Id {http.request.uuid}
        transport http {
            tls_client_auth try/pki/edge-client.pem try/pki/edge-client.key
            tls_trusted_ca_certs try/pki/internal-ca.pem
            tls_server_name backend.internal
            versions 2
            response_header_timeout 2s
        }
    }
}
```

`browser.js`. Chromium runs with `HOME` set to `try/chrome-home`, whose NSS database (created by `run-all.sh` with `certutil`) trusts the two lab CAs, so certificates are validated exactly as for a public site, with no flag that skips errors. `--host-resolver-rules` maps the lab names to 127.0.0.1, and `~NOTFOUND` makes one name fail as NXDOMAIN:

```javascript
// Lab 02 and Lab 03: what Chromium does and shows. It runs with its own HOME, whose NSS database trusts the lab's two CAs,
// so certificates are validated for real (no flags that skip errors).
// usage: HOME=try/chrome-home [FORCE=1] node browser.js '[[url, label], ...]'     FORCE=1: HTTP/3 to www.shop.test:8443 at once
const { chromium } = require('playwright');
const MAP = 'MAP www.shop.test 127.0.0.1, MAP api.shop.test 127.0.0.1, MAP backend.internal 127.0.0.1, MAP shop.test 127.0.0.1, MAP nx.shop.test ~NOTFOUND';
(async () => {
  const browser = await chromium.launch({ args: [`--host-resolver-rules=${MAP}`, '--no-proxy-server'].concat(process.env.FORCE ? ['--origin-to-force-quic-on=www.shop.test:8443'] : []) });
  const page = await (await browser.newContext()).newPage();
  let status = null;                                                // the navigation's HTTP status, even if an error page replaces it
  page.on('response', r => { if (r.request().isNavigationRequest() && r.request().frame() === page.mainFrame()) status = r.status(); });
  const visit = async (url, label) => {
    status = null;
    try {
      const r = await page.goto(url, { timeout: 5000 });
      const chain = []; for (let q = r.request(); q; q = q.redirectedFrom()) chain.unshift(q);
      const hops = [];
      for (const q of chain.slice(0, -1)) { const rr = await q.response(); hops.push(`${q.url()} -> ${rr.status()} ${rr.headers()['non-authoritative-reason'] || ''}`.trim()); }
      const proto = await page.evaluate(() => performance.getEntriesByType('navigation')[0].nextHopProtocol);
      console.log(`${label.padEnd(26)} ${r.status()} over ${proto}: ${(await r.text()).trim() || '(empty body)'}${hops.length ? '   redirects: ' + hops.join(', ') : ''}`);
    } catch (e) {
      const why = status ? `HTTP ${status} with an empty body: Chromium shows its own error page instead` : e.message.split('\n')[0].replace(/^page\.goto: /, '');
      console.log(`${label.padEnd(26)} ${why}`);
    }
  };
  for (const [url, label] of JSON.parse(process.argv[2])) await visit(url, label);
  await browser.close();
})();
```

The two log formatters:

```python
# Prints Caddy's JSON access log one request per line: time, protocol, TLS, host and path, status, duration.
import json, sys, datetime
for line in open(sys.argv[1]):
    e = json.loads(line); r = e["request"]; t = r.get("tls", {})
    tls = {0x0304: "TLS 1.3", 0x0303: "TLS 1.2"}.get(t.get("version"), "-")
    print(f'{datetime.datetime.fromtimestamp(e["ts"], datetime.UTC):%H:%M:%S.%f}'[:-3], r["proto"], tls, f'SNI {t.get("server_name", "-")}',
          r["host"] + r["uri"], e["status"], f'{e["duration"] * 1000:.1f} ms', sep="  ")
```

```python
# Prints the error entries of Caddy's log one per line: time, what failed, the request, and the status sent to the client.
import json, sys, datetime
for line in open(sys.argv[1]):
    if not line.startswith("{"): continue
    e = json.loads(line)
    if e.get("logger", "").startswith("http.log.error"):
        r = e["request"]
        print(f'{datetime.datetime.fromtimestamp(e["ts"], datetime.UTC):%H:%M:%S.%f}'[:-3], e["level"], f'"{e["msg"]}"',
              f'{r["method"]} {r["uri"]} ({r["proto"]})', f'status {e.get("status")}', sep="  ")
```

`run-all.sh`, the exact commands behind every transcript:

```bash
#!/usr/bin/env bash
# Runs every H21 lab and writes the transcripts the module quotes (out/). Needs root: port 53 and 443, iptables, tcpdump,
# and for Lab 04 one line added to /etc/hosts (restored on exit, with every server stopped).
cd "$(dirname "$0")"; B=rust/target/release; J="env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS java"
NP="env -u HTTPS_PROXY -u https_proxy -u HTTP_PROXY -u http_proxy"          # this sandbox's proxy variables: local traffic only
cp /etc/hosts try/hosts.orig 2>/dev/null || { mkdir -p try; cp /etc/hosts try/hosts.orig; }
trap 'cp try/hosts.orig /etc/hosts; iptables -D INPUT -i lo -p tcp --dport 8446 -j DROP 2>/dev/null; ./srv.sh stop' EXIT
./srv.sh stop; rm -rf out try/*.log try/acme-*-data; mkdir -p out; [ -f try/pki/public-ca.pem ] || ./make-cert.sh > /dev/null
curlw() { curl -sS -o /dev/null --noproxy '*' --cacert try/pki/public-ca.pem -w 'HTTP %{http_code}\n' "$@" 2>&1 |   # one line: the error, or the status
          sed -e 's/^curl: (\([0-9]*\)) \(.*\)/exit \1: \2/' -e '/^HTTP 000$/d' -e 's/^HTTP \([1-9]\)/exit 0, HTTP \1/' | head -1; }
chrome() { $NP HOME=$PWD/try/chrome-home node browser.js "$1"; }
if [ ! -d try/chrome-home ]; then mkdir -p try/chrome-home/.pki/nssdb; certutil -d sql:try/chrome-home/.pki/nssdb -N --empty-password
  for ca in public internal; do certutil -d sql:try/chrome-home/.pki/nssdb -A -t "C,," -n "H21 $ca" -i try/pki/$ca-ca.pem; done; fi

./srv.sh start D $J java/Trace.java dns >/dev/null
./srv.sh start B1 $B/backend name=backend-1 port=9001 >/dev/null; ./srv.sh start B2 $B/backend name=backend-2 port=9002 >/dev/null
PORT=8443 ./srv.sh start C $NP caddy run --config caddy/Caddyfile --adapter caddyfile
PORT=8445 ./srv.sh start X openssl s_server -accept 8445 -tls1_3 -cert try/pki/expired.pem -key try/pki/expired.key -www

# Lab 01: the whole trace, narrated by the client, seen by each server, and on the wire
tcpdump -i lo -w try/trace.pcap -U 'udp port 53 or tcp port 8443 or tcp port 9001 or tcp port 9002' >/dev/null 2>&1 & tp=$!; sleep 1
$J java/Trace.java 'http://WWW.Shop.test:8443/search?q=caf%C3%A9#top' > out/01-trace.txt
sleep 1; kill $tp; wait $tp 2>/dev/null
grep -v listening try/D.log > out/01-dns-server.txt
python3 -I accesslog.py try/edge-access.log > out/01-edge.txt
grep -h -v listening try/B1.log try/B2.log | sort -k6 > out/01-backends.txt
tshark -r try/trace.pcap -d tcp.port==8443,tls -Y 'dns || tcp.flags.syn == 1 || tls.handshake.type == 1 || tls.handshake.type == 2 || tls.record.content_type == 21' \
  -T fields -e frame.time_relative -e tcp.srcport -e udp.srcport -e tcp.dstport -e udp.dstport -e _ws.col.Protocol -e _ws.col.Info 2>/dev/null |
  awk -F'\t' '{printf "%8.1f ms  %5s -> %-5s %-7s %s\n", $1 * 1000, $2 $3, $4 $5, $6, substr($7, 1, 95)}' > out/01-wire.txt
{ dig @127.0.0.54 +noall +answer _8443._https.www.shop.test HTTPS; dig @127.0.0.54 +noall +answer www.shop.test A
  dig @127.0.0.54 nx.shop.test A | grep -E "status:"; } > out/01-dig.txt

# Lab 02: Chromium: HTTP/3 forced, then left to Alt-Svc, then HSTS on a typed http:// URL
{ echo "-- --origin-to-force-quic-on=www.shop.test:8443"
  FORCE=1 chrome '[["https://www.shop.test:8443/","visit 1"],["https://www.shop.test:8443/","visit 2"]]'
  echo "-- no flag: discovery through the Alt-Svc header only"
  chrome '[["https://www.shop.test:8443/","visit 1"],["https://www.shop.test:8443/","visit 2"],["https://www.shop.test:8443/","visit 3"],["http://www.shop.test:8443/","typed http://, visit 4"]]'; } > out/02-browser.txt

# Lab 04 (first part): mTLS between the edge and a backend, probed directly
{ echo "-- no client certificate"; $B/probe addr=127.0.0.1:9001 sni=backend.internal ca=try/pki/internal-ca.pem
  echo "-- the edge's client certificate"; $B/probe addr=127.0.0.1:9001 sni=backend.internal ca=try/pki/internal-ca.pem client=edge-client
  echo "-- the edge's certificate, TLS 1.2 only"; $B/probe addr=127.0.0.1:9001 sni=backend.internal ca=try/pki/internal-ca.pem client=edge-client tls=12
  echo "-- the backend's log"; tail -3 try/B1.log; } > out/04-mtls.txt

# Lab 03: a failure at every layer. For each: the Java trace, the Rust probe or curl, and what a server logged
iptables -I INPUT -i lo -p tcp --dport 8446 -j DROP
tcpdump -i lo -l -n 'tcp port 8444 or tcp port 8446' 2>/dev/null > try/fail-tcp.txt & tp=$!; sleep 1
for u in nx.shop.test:8443 www.shop.test:8444 www.shop.test:8446; do echo "-- https://$u/"; $J java/Trace.java https://$u/ | tail -2; done > out/03-java-dns-tcp.txt
sleep 1; kill $tp; wait $tp 2>/dev/null
awk '{print $1, $2, $3, $4, $5, $6, $7}' try/fail-tcp.txt | sed 's/,$//' > out/03-tcp-wire.txt
{ echo "-- https://www.shop.test:8445/ offering TLS 1.2 only"; $J java/Trace.java https://www.shop.test:8445/ tls=TLSv1.2 | tail -2
  echo "-- https://www.shop.test:8445/ (TLS 1.3, expired certificate)"; $J java/Trace.java https://www.shop.test:8445/ | tail -2
  echo "-- openssl s_server's log"; grep -i -E "error|alert" try/X.log | sed 's/^[0-9A-F]*:error:/error:/'; } > out/03-java-tls.txt
{ echo "-- SNI shop.test, a name the edge has no certificate for"; $B/probe sni=shop.test
  echo "-- the expired certificate"; $B/probe addr=127.0.0.1:8445; } > out/03-probe-tls.txt
{ printf '%-20s %s\n' nx.shop.test:8443 "$(curlw https://nx.shop.test:8443/)"
  printf '%-20s %s\n' www.shop.test:8444 "$(curlw --resolve www.shop.test:8444:127.0.0.1 https://www.shop.test:8444/)"
  printf '%-20s %s\n' www.shop.test:8446 "$(curlw --connect-timeout 3 --resolve www.shop.test:8446:127.0.0.1 https://www.shop.test:8446/)"
  printf '%-20s %s\n' www.shop.test:8445 "$(curlw --tls-max 1.2 --resolve www.shop.test:8445:127.0.0.1 https://www.shop.test:8445/)  (TLS 1.2 only)"
  printf '%-20s %s\n' www.shop.test:8445 "$(curlw --resolve www.shop.test:8445:127.0.0.1 https://www.shop.test:8445/)"
  printf '%-20s %s\n' shop.test:8443 "$(curlw --resolve shop.test:8443:127.0.0.1 https://shop.test:8443/)"
  printf '%-20s %s\n' backend.internal:9001 "$(curlw --cacert try/pki/internal-ca.pem --resolve backend.internal:9001:127.0.0.1 https://backend.internal:9001/)"
  printf '%-20s %s\n' www.shop.test:8443 "$(curlw --resolve www.shop.test:8443:127.0.0.1 https://www.shop.test:8443/slow/5000)  (/slow/5000)"
} > out/03-curl.txt
chrome '[["https://nx.shop.test:8443/","DNS: NXDOMAIN"],["https://www.shop.test:8444/","TCP: RST"],["https://www.shop.test:8446/","TCP: SYN dropped"],["https://www.shop.test:8445/","TLS: expired certificate"],["https://shop.test:8443/","TLS: unknown SNI"],["https://backend.internal:9002/","TLS: mTLS backend"],["https://www.shop.test:8443/slow/5000","HTTP: backend too slow"]]' > out/03-browser.txt
{ echo "-- GET /slow/5000 (the backend answers after 5 s, the edge waits 2 s for response headers)"
  $J java/Trace.java https://www.shop.test:8443/slow/5000 requests=1 | grep HTTP
  ./srv.sh stop B1; ./srv.sh stop B2
  echo "-- both backends stopped"; $J java/Trace.java https://www.shop.test:8443/ requests=1 | grep HTTP; } > out/03-java-http.txt
printf '%-20s %s\n' www.shop.test:8443 "$(curlw --resolve www.shop.test:8443:127.0.0.1 https://www.shop.test:8443/)  (both backends stopped)" >> out/03-curl.txt
chrome '[["https://www.shop.test:8443/","HTTP: backends down"]]' >> out/03-browser.txt
python3 -I errorlog.py try/C.log > out/03-edge-errors.txt

# Lab 04 (second part): certificate automation. A private ACME CA, and an edge that gets its certificate from it
printf '127.0.0.1 ca.internal www.shop.test\n' >> /etc/hosts               # so the CA can reach the edge to validate it
PORT=9443 ./srv.sh start CA $NP caddy run --config caddy/acme-ca.Caddyfile --adapter caddyfile
PORT=443 ./srv.sh start AE $NP caddy run --config caddy/acme-edge.Caddyfile --adapter caddyfile
for _ in $(seq 60); do grep -q -e "certificate obtained successfully" -e "could not get" try/AE.log && break; sleep 1; done
{ echo "-- the edge's log"; grep -o '"msg":"[^"]*"' try/AE.log | grep -E "obtaining|challenge|served key|validations|obtained"
  echo "-- the certificate it now serves"
  echo | openssl s_client -connect 127.0.0.1:443 -servername www.shop.test 2>/dev/null | openssl x509 -noout -subject -issuer -dates -ext subjectAltName
  $NP curl -sS --cacert try/acme-ca-data/pki/authorities/h21/root.crt https://www.shop.test/; } > out/04-acme.txt
```

### Lab 01: the narrated trace (21.01)

The Lab 01 block of `run-all.sh` starts the DNS server, both backends and the edge, captures `lo`, runs `Trace.java` against `http://WWW.Shop.test:8443/search?q=caf%C3%A9#top`,  
and collects the DNS server's, the edge's and the backends' view, the wire, and `dig`. To run it by hand:

```bash
J="env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS java"          # quiets JVM banners where those variables are set
./srv.sh start D $J java/Trace.java dns
./srv.sh start B1 rust/target/release/backend name=backend-1 port=9001
./srv.sh start B2 rust/target/release/backend name=backend-2 port=9002
PORT=8443 ./srv.sh start C caddy run --config caddy/Caddyfile --adapter caddyfile
$J java/Trace.java 'http://WWW.Shop.test:8443/search?q=caf%C3%A9#top'
dig @127.0.0.54 +noall +answer _8443._https.www.shop.test HTTPS
./srv.sh stop
```

The outputs are quoted in 21.01, steps 01 to 10.

Try this:

- Run the trace with `requests=5` and watch the backends alternate, and the edge's access log show five requests on one TLS connection.
- Change the `alpn` in the DNS server to `h2` only and rerun `dig`; then remove the HTTPS record and confirm that the trace continues with "no record".
- Run the trace against `https://api.shop.test:8443/`: the edge's certificate covers that name too (a second subjectAltName),  
  and the DNS server has no HTTPS record for it, so the trace reports "no record" and continues on TCP.

### Lab 02: Chromium's view, HTTP/3 and HSTS (21.01)

The Lab 02 block runs `browser.js` twice: once with `--origin-to-force-quic-on`, once relying on `Alt-Svc`, ending with a typed `http://` URL.  
The output is quoted in 21.01 steps 02 and 12.

Try this:

- Add `--enable-logging=stderr --v=1` to Chromium's arguments and look for the HSTS and QUIC decisions in its log.
- Open a new browser context between visits (a fresh profile) and confirm that the typed `http://` URL is no longer rewritten: dynamic HSTS lives in the profile.

### Lab 03: a failure at every layer (21.02)

The Lab 03 block breaks one layer at a time: a name the DNS server does not know, a port with no listener (8444), a port whose SYNs `iptables` drops (8446),  
`openssl s_server` on 8445 with the expired certificate and TLS 1.3 only, an SNI the edge has no certificate for, a backend reached without a client certificate,  
a slow backend, and stopped backends. Each case is run with `Trace.java` or the probe, with curl, and with Chromium, and the servers' logs are collected.  
The outputs are quoted in 21.02.

Try this:

- Replace the `DROP` rule with `-j REJECT --reject-with tcp-reset` and see the timeout become a refusal: a firewall can look like either.
- Set the edge's `response_header_timeout` to 10 s and request `/slow/5000`: the 504 becomes a 200 after 5 s.
- Add `lb_try_duration 5s` to the edge's `reverse_proxy` and stop only one backend: from memory, Caddy then retries the other backend, so the user sees no 502.

### Lab 04: mTLS inside, and certificate automation (21.02, 21.03)

The first part probes a backend directly: without a client certificate, with the edge's, and with TLS 1.2.  
The second part starts a private ACME CA (Caddy's `acme_server`) and an edge whose configuration has no certificate at all.  
`/etc/hosts` points `ca.internal` and `www.shop.test` at 127.0.0.1 for the duration, so that the edge can reach the CA and the CA can connect back to the edge on port 443 for the challenge.

```caddyfile
# Lab 04: a private ACME certificate authority (Caddy's built-in step-ca based server), as an internal PKI would run one.
{
    admin off
    skip_install_trust
    http_port 9080
    storage file_system try/acme-ca-data
    pki {
        ca h21 {
            name "H21 ACME CA"
        }
    }
}

https://ca.internal:9443 {
    tls {
        issuer internal {
            ca h21
        }
    }
    acme_server {
        ca h21
    }
}
```

```caddyfile
# Lab 04: an edge that gets its certificate by ACME from the private CA, with no certificate file in its configuration.
# It must listen on 443, where the CA connects to solve the TLS-ALPN-01 challenge.
{
    admin off
    skip_install_trust
    storage file_system try/acme-edge-data
    auto_https disable_redirects
}

https://www.shop.test {
    tls {
        ca https://ca.internal:9443/acme/h21/directory
        ca_root try/acme-ca-data/pki/authorities/h21/root.crt
    }
    respond "certificate obtained by ACME
"
}
```

The outputs are quoted in 21.02 (mTLS) and 21.03 decisions 04 and 05.

Try this:

- Read the edge's full log in `try/AE.log`: the challenge type, the order URL, and the renewal window Caddy computes for a 12-hour certificate.
- After the certificate is issued, stop the CA and restart the edge, and check whether the edge still serves: ACME is needed to obtain and renew a certificate, not to serve one already in `try/acme-edge-data`.

---

## 21.07 Exercises

### Exercise 01

From 21.01's trace and wire transcripts: how long did the first request take from the HTTP write to the response,  
and how long the second? Which parts of the difference are visible in the edge's access log and the capture?  
Why does the TLS step look like 130 ms in the trace when the server answered in under 1 ms?

### Exercise 02

Users in one office report `ERR_CONNECTION_TIMED_OUT` for `api.example.com`; everyone else is fine, including the same users at home.  
List the hypotheses by layer, and for each, the one observation that would confirm or rule it out.

### Exercise 03

Lab 02 left two explanations for Chromium staying on HTTP/2 when HTTP/3 was offered by `Alt-Svc`: connection reuse, and a rule about locally installed roots.  
Design an experiment with the lab's tools that separates them.

### Exercise 04

An edge waits 2 s for response headers. The backend allows its database 5 s. The client SDK times out at 3 s and retries any 5xx twice.  
Follow a POST whose database work takes 4 s through all three, count how many times the work is done, then give a corrected configuration.

### Exercise 05

After a certificate renewal at the edge, dashboards show a spike of TLS alert 48 (`unknown_ca`) received from clients, mostly from older Android devices and some partners'  
Java services; browsers on desktops are fine.  
What happened, how do you confirm it with `openssl s_client`, and what is the fix?

### Exercise 06

Write the HSTS rollout plan for a domain with 40 subdomains, some run by third parties, ending in preload.

### Exercise 07

Lab 04's backend refuses TLS 1.2.  
Change one line of `backend.rs` so that it also accepts TLS 1.2, then predict what the probe reports with `tls=12` and no client certificate: which alert,  
and whether the probe calls it a handshake failure or a failure after the handshake. Run it.

---

## 21.08 Solutions

### Solution 01

First request: written at 348.0 ms, response at 364.9 ms, about 17 ms. Second: 367.4 ms to 376.8 ms, about 9 ms.  
The edge's access log gives its own share: 3.2 ms and 8.5 ms.  

Both include the edge opening a connection to a backend, because each backend was dialled on its first use: the capture shows backend-2's  
TCP and TLS handshake at 288.8 to 289.3 ms and backend-1's at 312.7 to 318.9 ms, about 6 ms, which accounts for most of the second request's 8.5 ms at the edge.  
Most of the rest is the client: a fresh JVM running its response-reading code for the first time. A third request would reuse both backend connections and be faster still.  
The TLS step is slow for the same reason: the first handshake in a fresh JVM loads and compiles the TLS and crypto classes (H20 measured about 300 ms).  
The capture is the honest clock: ClientHello at 214.7 ms, ServerHello at 215.6 ms.

### Solution 02

DNS: the office uses its own resolver, which may have a stale or split-horizon answer. Compare `dig api.example.com` from the office and from outside; a different address confirms it.  
TCP: the office firewall or proxy drops traffic to that address or port. A `tcpdump` (or `curl -v`) from an office machine showing SYNs without SYN-ACKs,  
while the same address answers from outside, confirms it. HTTP/3 only: if the office drops UDP 443 and the client does not fall back,  
the symptom is a timeout; a browser would fall back, so check which client the users run and whether forcing TCP (`curl --http2`) works.  

MTU: a path that drops large packets (a tunnel with a broken path MTU discovery) lets the TCP handshake through and then stalls in TLS, when the server's certificate flight is large (H02, H04);  
the signature is a connection that opens and then hangs at the ClientHello's answer.  
The browser's own error text separates the first three: `ERR_NAME_NOT_RESOLVED` would be DNS, a connect timeout is TCP, a hang after connecting is MTU or TLS.

### Solution 03

Make visit 2 need a new connection while the browser keeps what it learned.  
In one browser context, run visit 1 so that Chromium stores the `Alt-Svc` entry (it lives in the profile), restart the edge so that the open HTTP/2 connection is closed, then visit again.  
If visit 2 uses h3, reuse was the whole explanation.  
If it opens a new connection and still uses h2, the root rule is the remaining candidate, and there is no need to infer it:  
Chromium's net-log (`--log-net-log=netlog.json`) records each alternative-service decision with its reason.  
A final check repeats the experiment with a certificate from a publicly trusted CA, which needs a real domain, since no public CA issues for `.test`.

### Solution 04

At 2 s the edge returns 504; the backend keeps working.  
At 3 s the SDK would have timed out anyway, but it already has the 504 and retries: a second POST reaches a backend, which starts the work again. Same at 4 s for the third attempt.  
The first attempt commits at 4 s, the second at about 6 s, the third at about 8 s: the work is done three times, and the client sees three 504s and reports failure.  
Corrected: the database limit inside the backend at 3 s, the backend's own request deadline at 3.5 s, the edge at 4 s, the SDK at 5 s, timeouts shrinking inwards.  
The SDK retries only on errors that prove the request was not processed (connection refused, the 502 class) or with an idempotency key the backend honours, and never more than its retry budget.

### Solution 05

The renewal changed the chain. Either the edge now serves only the leaf without its intermediate (desktop browsers often fetch or cache missing intermediates;  
Android and Java do not, from memory), or the new certificate chains to a root that older trust stores do not have.  
Confirm with `openssl s_client -connect api.example.com:443 -servername api.example.com -showcerts`: count the certificates sent and read each issuer.  
If the intermediate is missing, serve the full chain file.  
If the root is too new for old clients, ask the CA for a chain to an older cross-signed root, or use a second certificate from another CA for those clients.  
Alert 48 is the clients telling the server "I cannot build a chain to anything I trust" (21.02).

### Solution 06

01: inventory every subdomain from DNS zone files, certificate transparency logs and the CDN configuration, and list who runs each.  
02: give every subdomain https with a valid certificate, or delete it.  
03: send HSTS on the apex and `www` with `max-age=300`, without `includeSubDomains`, and watch errors.  
04: add `includeSubDomains` with `max-age=300`, then raise it in steps (one day, one week, one month), each held long enough to see problems, especially for third-party hosts.  
05: reach `max-age=31536000` (preload requires at least one year, from memory), add `preload`, redirect http to https on the apex, and submit.  
06: keep the inventory in the review checklist, because a new http-only subdomain is now broken in every browser from its first day.

### Solution 07

Change `with_protocol_versions(&[&rustls::version::TLS13])` to `with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])`.  
Built as a copy and run on port 9011:

```bash
rust/target-x12/release/backend name=backend-x port=9011 &
rust/target/release/probe addr=127.0.0.1:9011 sni=backend.internal ca=try/pki/internal-ca.pem tls=12
rust/target/release/probe addr=127.0.0.1:9011 sni=backend.internal ca=try/pki/internal-ca.pem client=edge-client tls=12
```

```text
-- TLS 1.2, no client certificate
    0.2 ms  TCP: connected to 127.0.0.1:9011
    4.0 ms  TLS: TLSv1_2, TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, ALPN http/1.1, server certificate CN=backend.internal
    4.0 ms  TLS handshake FAILED: received fatal alert: CertificateRequired  ->  the server sent the TLS alert CertificateRequired and closed
-- TLS 1.2, the edge's client certificate
    0.1 ms  TCP: connected to 127.0.0.1:9011
    7.1 ms  TLS: TLSv1_2, TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, ALPN http/1.1, server certificate CN=backend.internal
    7.1 ms  HTTP: HTTP/1.1 200 OK, 202 bytes in all
            x-backend: backend-x
            x-backend-saw: HTTP/1.1 from CN=edge
-- the backend's log
backend-x: TLS handshake with 127.0.0.1:49052 failed: peer sent no certificates
backend-x: GET / HTTP/1.1 from TLS client CN=edge, x-forwarded-for=-, x-request-id=-
```

The probe now reports a handshake failure, not a failure after the handshake: in TLS 1.2 the server sends its Finished after the client's, so the client is still inside the handshake when the rejection arrives.  
The alert is again `CertificateRequired`. That code was defined by TLS 1.3 (116), and `rustls` sends it in TLS 1.2 too;  
other TLS 1.2 servers send `handshake_failure` (40) or `bad_certificate` (42) for the same case (from memory),  
so dashboards that group by alert code should expect several codes for one cause.

---

## 21.09 Takeaways

- One HTTPS fetch is a chain of decisions: HSTS chooses the scheme, DNS the address and possibly the protocol, TLS the version, certificate and application protocol, the edge the backend.  
  Each can be observed and timed.
- The user's TLS ends at the edge. Behind it is a different connection, a different client (the edge), often a different HTTP version, and a user known only through headers.
- The second request on a connection skips DNS, TCP and TLS. Most of the speed of the web is connection reuse and edges near users.
- Each layer fails with its own signature. DNS and TCP failures leave no trace in application logs;  
  TLS failures are logged by the side that detects them and seen as an alert code by the other;  
  failures behind a proxy reach the user as 502 or 504 and are explained only in the proxy's error log.
- 502 means no valid response was obtained; 504 means the backend may still be working. Retries and timeouts must respect the difference.
- For a multi-region API: terminate TLS 1.3 at anycast edges with HTTP/3 and fallback, use HTTP/2 and mTLS with short-lived workload certificates inside,  
  automate every certificate with ACME and two CAs, share and rotate ticket keys, route QUIC by Connection ID, order timeouts from the outside in, and mint a request ID at the edge.
- The outages that happen in practice are operational: expired certificates on hops no one looks at, DNS caches during failover,  
  UDP blocked without fallback, `includeSubDomains` without an inventory, and timeouts that let retries duplicate work.
- Diagnose by locating the last layer that worked, then reading both sides' evidence at the next one. A layer-by-layer probe, run from where the users are, does most of the work.

---
