<!-- markdownlint-disable MD001 -->
<!-- markdownlint-disable MD012 -->
<!-- markdownlint-disable MD024 -->
<!-- markdownlint-disable MD025 -->
<!-- markdownlint-disable MD026 -->
<!-- markdownlint-disable MD029 -->
<!-- markdownlint-disable MD033 -->
<!-- markdownlint-disable MD040 -->
<!-- markdownlint-disable MD056 -->
<!-- markdownlint-disable MD060 -->

# money debited, no ticket (and double charges)

## 0. What the interviewer grades here

Payments scenarios add two signals on top of the usual debugging ones:

| Signal                       | What the interviewer is listening for                                             |
|------------------------------|-----------------------------------------------------------------------------------|
| Precision about money        | Do you separate "payment succeeded" from "we were notified" from "ticket issued"? |
| Customer obligation          | Do you treat "money moved, no outcome" as a debt that must be resolved?           |
| Two symptoms, two mechanisms | Do you avoid forcing one root cause onto different symptoms?                      |
| Distrust of monitors         | Do you notice when a monitor's "all good" contradicts reality?                    |
| Today plan completeness      | Find everyone affected, resolve them, stop new cases. All three.                  |
| Idempotency fluency          | Can you say exactly **where** and **on what key**?                                |

---

## 1. The problem (as given)

- Flow: `POST /bookings` (PENDING, 10 min hold) -> pay at gateway -> webhook `POST /payments/callback` -> CONFIRMED + ticket. Client polls.
- ~2 weeks: "money debited, no ticket" ~0.4%; "charged twice" ~0.05%.
- Worse 18:00-22:00, near zero overnight.
- Gateway shows SUCCESS for all of them.
- Nightly reconciliation: **no alerts**.
- No booking-service deploys in 3 weeks.

---

## 2. The conversation arc

```mermaid
flowchart LR
    A[1. Restate, name the money states] --> B[2. Read the signals]
    B --> C[3. Two hypothesis trees, ranked, with checks]
    C --> D[4. Today plan: find, resolve, stop]
    D --> E[5. Targeted questions, update out loud]
    E --> F[6. Two mechanisms + detection gap]
    F --> G[7. Long-term: decouple, idempotency, state machine, recon]
    G --> H[8. 30-second wrap]
    E -->|new data| C
```

---

## 3. Step by step

### Step 1: Restate and name the states

**Intention:** in payments, vocabulary is half the answer. Separate the three facts that can disagree.

Good:

```text
Three different facts can diverge here: the payment (money captured at the gateway), the notification (webhook reaching us), and fulfilment (ticket issued by the operator).  
The gateway says SUCCESS, so the payment happened. The failure is in notification or fulfilment.

And there are two symptoms: missing tickets and double charges. I'll treat them as possibly two mechanisms.
```

Weak:

| Weak opening                                          | Why it hurts                                                  |
|-------------------------------------------------------|---------------------------------------------------------------|
| "Payment is failing for some users"                   | Wrong: gateway says SUCCESS. Money moved                      |
| Treating both symptoms as one problem                 | Double charge needs a second payment; missing ticket does not |
| Starting with the 10-min hold without asking why late | A cause needs a "why"                                         |

---

### Step 2: Read the signals

Good:

```text
Two weeks, no deploys: something external changed: a dependency, a partner, an input format.

Worse at peak: load-dependent; likely a dependency whose latency grows with traffic.

Gateway SUCCESS: the money side worked; the fault is downstream of payment.

Recon shows no alerts while 0.4% of paid bookings have no ticket.  
Both can't be true if recon works.
The safety net is broken. That's a finding in itself.

Double charge is 8x rarer than missing ticket: it likely needs an extra action, like a user retry, on top of the same delay.
```

Weak:

| Weak reading                     | Why it is wrong                                                     |
|----------------------------------|---------------------------------------------------------------------|
| Ignoring "recon shows no alerts" | It contradicts the complaint rate; the monitor is the first suspect |
| Ignoring the double charges      | Half the problem statement                                          |
| "No deploys, so nothing changed" | Dependencies, partners and data formats change without your deploys |

---

### Step 3: Ranked hypotheses with checks (two trees)

Good:

```text
1. Webhook handler slow at peak -> gateway times out -> retries exhausted. Check: handler p99 vs gateway timeout, gateway delivery logs.
2. Late processing after hold expiry -> booking EXPIRED. Check: state transitions on paid bookings.
3. Operator rejects or fails ticket issue. Check: operator call error rate.
4. Webhook never arrives (auth, network). Check: gateway delivery logs vs our access logs.

Double charge:
1. Two payment intents for one booking, from a client retry. Check: count gateway txn ids per booking.
2. Our handler double-captures. Check: same.

Detection:
1. Recon is not reading or matching input. Check: rows parsed, rows matched.
```

Weak:

| Weak hypothesis                        | Better                                                                    |
|----------------------------------------|---------------------------------------------------------------------------|
| "Errors while confirming a ticket"     | Name the step and error: "operator issueTicket timing out"                |
| "Webhook retries cause double charges" | Retries report the **same** payment; double charge needs **two** payments |
| "Recon might have some error"          | "Recon parsed how many rows? Zero matched would explain zero mismatches"  |

---

### Step 4: Today plan (find, resolve, stop)

**Intention:** money owed to customers is the top priority. A complete plan has all three parts.

Good:

```text
Find: cohort query: gateway SUCCESS and booking not CONFIRMED; and bookings with more than one successful payment.  
Fix recon first if needed so I get everyone, not just complainers.

Resolve: seat still free -> issue ticket; seat resold or trip departed -> auto-refund; double charge -> refund the extra. Notify each customer.

Stop: before tonight's peak, make the handler acknowledge fast and do ticketing async;  
if that can't ship today, extend the hold for paid bookings so they never expire;  
block a second payment intent while one is in flight.
```

Weak:

| Weak plan                           | Missing                                                    |
|-------------------------------------|------------------------------------------------------------|
| "Re-run recon and notify customers" | No cohort, no ticket-vs-refund rule, nothing stops tonight |
| Only long-term fixes                | Customers keep losing money at 18:00                       |
| "Refund everyone"                   | Some can still get their ticket; refund loses the sale     |

---

### Step 5: Targeted questions

| #   | Question (how to phrase it)                                                   | Intention                      | If the answer is...                                          | Then say...                                                                    |
|-----|-------------------------------------------------------------------------------|--------------------------------|--------------------------------------------------------------|--------------------------------------------------------------------------------|
| 1   | "What's the callback handler's p99 at peak vs the gateway's webhook timeout?" | Ack too slow                   | 6-8 s vs 5 s timeout; 0.4% retries exhausted                 | "The gateway gives up on us. Now: why is the handler slow?"                    |
| 2   | "Can I see a trace of a slow callback? Which span holds the time?"            | What's slow inside the handler | 7 s in synchronous operator `issueTicket`                    | "Fulfilment is coupled to the ack. The operator degraded; that's the trigger." |
| 3   | "Which errors appear only at peak?"                                           | State and race evidence        | `expected PENDING, found EXPIRED`; `DuplicateKey on tickets` | "Paid bookings expire; retries race and the unique key saves us."              |
| 4   | "For double-charged bookings: one gateway txn or two?"                        | Retry vs second intent         | Two txns, second from client "Retry payment"                 | "No idempotency on payment creation. Client retry after slow PENDING."         |
| 5   | "What input does recon read, how many rows did it parse, how many matched?"   | Broken safety net              | Gateway renamed a column; 0 rows parsed, exit 0              | "Recon silently does nothing. Needs schema validation and zero-row alerts."    |
| 6   | "What changed about 2 weeks ago: operator, gateway, formats?"                 | External trigger               | Operator latency rose; gateway CSV changed                   | "Two external changes: one triggered, one blinded us."                         |

Weak questions:

| Weak question                               | Problem                               | Better version                                                                           |
|---------------------------------------------|---------------------------------------|------------------------------------------------------------------------------------------|
| "Any config change?" (reflex)               | No hypothesis behind it               | "Did the gateway timeout or retry policy change? That would explain retries exhausting." |
| "How is the error pattern at peak?" (vague) | Which errors? Where?                  | "Which errors appear only at peak, in the handler and the gateway logs?"                 |
| Not asking about recon                      | Leaves the broken monitor unexplained | Question 5                                                                               |

---

### Step 6: Converge on mechanisms

Good:

```text
Missing ticket: the callback handler calls the operator synchronously before returning 200.  
The operator degraded at peak to 6-9 s, the gateway times out at 5 s, retries 3 times, then gives up.  
If nothing lands within 10 minutes, the hold expires and the booking moves to EXPIRED. Money captured, no ticket.

Double charge: slow confirmation keeps the booking PENDING past 30 s, the client shows 'Retry payment', and with no idempotency on payment creation a second intent is created and paid.

Why undetected: recon parses 0 rows since the gateway renamed a column, and reports '0 mismatches'.

Root cause: fulfilment coupled to payment acknowledgement, paid bookings allowed to expire, no idempotency at two layers.  
Trigger: operator slowdown. Detection gap: silent recon.
```

Weak:

| Weak conclusion                             | Why                                                   |
|---------------------------------------------|-------------------------------------------------------|
| "Webhook failed, so no payment"             | Payment succeeded; notification failed                |
| "p99 is high because of timeout exhaustion" | Circular; the timeout is a result of the slow handler |
| "Duplicates are the main cause"             | Two kinds of duplicate, two different mechanisms      |

---

### Step 7: Long-term fix

Good:

```text
Decouple: the webhook does one short transaction: insert the payment keyed on gateway txn id, move the booking PENDING -> PAID, write an outbox event, return 200 in under a second.  
A ticketing worker calls the operator with retries and a circuit breaker, then PAID -> CONFIRMED, or REFUND_PENDING if rejected.

PAID never expires. Once money moves, we owe a ticket or a refund.

Idempotency at two layers: payment creation keyed on `booking_id` (one active intent per booking);  
webhook keyed on `gateway_txn_id` (unique constraint, conditional state transition, replay returns 200).

Don't trust push alone: poll gateway status for bookings PENDING over 2 minutes.

Recon that can't fail silently: schema validation, alert on zero rows, run hourly, publish mismatch rate.

Detect: gateway SUCCESS minus CONFIRMED gap; bookings with more than one payment; handler p99 vs gateway timeout.
```

Weak:

| Weak fix                          | Why                                                     |
|-----------------------------------|---------------------------------------------------------|
| "Idempotency keys or DB locks"    | Where? On what key? Two layers needed                   |
| "Increase the hold to 20 minutes" | Moves the cliff; paid bookings must never expire        |
| "Increase gateway timeout"        | Treats symptom; the ack should never wait on fulfilment |

---

### Step 8: 30-second wrap

```text
Two mechanisms, one trigger.  
A degraded operator made our synchronous webhook miss the gateway's timeout, so paid bookings expired; and slow confirmation drove client retries that created second payments.  
A recon parser broken by a gateway format change hid it for two weeks.  
Today: fix recon, find and resolve every affected customer, make the ack fast before peak.  
Long-term: async fulfilment with an outbox, two-layer idempotency, PAID never expires, gateway polling, and a recon that alerts on zero rows.
```

---

## 4. Model dialogue (condensed)

| Speaker     | Line                                                                                                                      |
|-------------|---------------------------------------------------------------------------------------------------------------------------|
| Candidate   | Restates. Names payment vs notification vs fulfilment. Two symptoms, likely two mechanisms. Recon "no alerts" is suspect. |
| Candidate   | Two hypothesis trees plus detection hypothesis, with checks. Today plan outline: find, resolve, stop.                     |
| Candidate   | "Handler p99 at peak vs gateway timeout?"                                                                                 |
| Interviewer | "6-8 s vs 5 s; 0.4% exhaust retries."                                                                                     |
| Candidate   | "Gateway gives up on us. Trace of the handler?"                                                                           |
| Interviewer | "7 s in synchronous operator call."                                                                                       |
| Candidate   | "Fulfilment coupled to ack. Double-charged bookings: one txn or two?"                                                     |
| Interviewer | "Two, second from client retry."                                                                                          |
| Candidate   | "Payment creation lacks idempotency. Recon: rows parsed and matched?"                                                     |
| Interviewer | "Zero; gateway renamed a column."                                                                                         |
| Candidate   | Mechanisms + completeness, today plan, long-term, detect, wrap.                                                           |

---

## 5. Phrases that signal seniority vs phrases that hurt

| Signals seniority                                                                       | Hurts                            |
|-----------------------------------------------------------------------------------------|----------------------------------|
| "Payment, notification and fulfilment are separate facts."                              | "The payment failed."            |
| "Recon says fine while customers say broken; recon is suspect."                         | Ignoring the recon clue          |
| "Two symptoms, likely two mechanisms."                                                  | "Duplicates are the main cause." |
| "Money moved, so we owe a ticket or a refund."                                          | "Notify the customers."          |
| "Idempotency on payment creation keyed by booking, and on the webhook keyed by txn id." | "Idempotency keys or DB locks."  |
| "Ack fast, fulfil async."                                                               | "Increase the timeout."          |

---

## 6. Self-check

- [ ] Did I separate payment, notification and fulfilment?
- [ ] Did I treat the two symptoms separately?
- [ ] Did I explain why recon showed no alerts?
- [ ] Did my today plan find, resolve **and** stop?
- [ ] Did I decide ticket vs refund per case?
- [ ] Did I name idempotency location and key for both layers?
- [ ] Does my design guarantee paid bookings always reach an outcome?
- [ ] Did I add detection for each failure path?

---

## 7. Reusable question bank for payment / async-callback incidents

| Category        | Question                                                              | Intention                        |
|-----------------|-----------------------------------------------------------------------|----------------------------------|
| States          | "What does each system say: gateway, our DB, the fulfilment partner?" | Locate where states diverge      |
| Ack path        | "Callback p99 vs the sender's timeout? Retry policy?"                 | Is the sender giving up on us?   |
| Ack path        | "What does the handler do before returning 200?"                      | Sync work on the ack path        |
| Duplicates      | "One external txn or two per affected order?"                         | Retry replay vs second payment   |
| Idempotency     | "What's the dedupe key at each step?"                                 | Find unprotected steps           |
| Expiry          | "Can a paid order still expire or be released?"                       | Find money-without-outcome paths |
| Safety nets     | "What does recon read, how many rows parsed and matched?"             | Is the monitor actually working? |
| External change | "Any partner, format, SLA or latency change in that window?"          | Triggers outside our deploys     |
| Blast radius    | "How many customers, how much money, since when?"                     | Priority and comms               |

---
