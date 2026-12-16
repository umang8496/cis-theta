# Scenario-Based Problems

Production incidents worked through as interview guides: the problem as given, how to reason through it, the questions to ask, and the fixes.

- [01 - p99 latency spike that a rollback did not fix](./01-p99-latency-incident-spike-that-a-rollback-did-not-fix/README.md)  
  A seat-availability API's p99 jumps from 300 ms to 2.5 s while p50 stays flat, and rolling back the latest deploy changes nothing.  
  Covers tail latency, row-lock contention and connection-pool exhaustion.

- [02 - Money debited, no ticket (and double charges)](./02-money-debited-without-ticket/README.md)  
  Customers pay successfully but get no ticket, and some are charged twice, while nightly reconciliation reports no problems.  
  Covers slow webhooks, idempotency, asynchronous fulfilment and reconciliation that fails silently.

- [03 - Search shows sold seats (Kafka indexer lag)](./03-search-shows-sold-seats-kafka-indexer-lag/README.md)  
  Search shows sold seats as available because indexer lag builds up every evening, and doubling the consumer pods has no effect.  
  Covers hot partitions, per-partition throughput limits and changing a partition key safely.

- [04 - The outage that outlived its cause (metastable retry storm)](./04-outage-that-outlived-its-cause-metastable-retry-storm/README.md)  
  A 20-second Redis failover turns into a 45-minute outage, and adding pods makes it worse.  
  Covers retry amplification, load shedding, circuit breakers and health-probe design.
