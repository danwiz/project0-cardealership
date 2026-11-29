# Immutable signed-pin offline provider protocol checks

**Scope:** contract planning and synthetic failure/response checks only. No cloud SDK, credentials, bucket/container, network, object-lock configuration, or production mutation. This work is stacked on draft PR #77 and linked to security issue #29. Do not merge or deploy on the basis of this test suite.

## Provider contract matrix

| Backend | Create-only requirement | Exact read requirement | State |
| --- | --- | --- | --- |
| AWS S3 | `PUT` with `If-None-Match: *` | `GET` with independently witnessed `versionId` | Offline plan and guard only |
| Azure Blob | `PUT` with `If-None-Match: *` | `GET` with independently witnessed `versionid` | Offline plan and guard only |
| Google Cloud Storage | `POST` upload with `ifGenerationMatch=0` | `GET` with independently witnessed numeric `generation` | Offline plan and guard only |
| Ceph RGW | No approved atomic conditional-create mapping | No approved exact-read mapping | BLOCKED pending release/topology proof |

These are *mandatory preconditions*, not complete HTTP requests or SDK implementations. The future adapter must bind the actual outgoing request to the plan at its authenticated transport boundary, perform exact historical read-back, verify the signed payload, and anchor a separately administered, monotonic witness receipt. The object-name encoding is reversible and is **not** secret redaction.

## Synthetic coverage

`ImmutablePinObjectProtocolTest` exercises: required conditional create predicates; rejection of dropped/altered predicates and wrong request method/key; explicit version/generation-qualified GET; refusal of latest/missing versions; response identity mismatch; denied/ambiguous/conflict statuses; lost acknowledgment; delete-marker and noncurrent-version replacement simulation; malformed Unicode/boundary aliases; Ceph fail-closed; and non-implementation of the durable store interface.

`ImmutableSignedPinDocumentAdapterAcceptanceTest` separately covers first-writer-wins concurrency, unknown-commit read-back, read outage, revision collision, stale read and simulated tamper, but its in-memory map is not a real immutable store.

## Release gates — NOT RUN / NO-GO

1. Independently validate each SDK and real service's conditional-create semantics under simultaneous conflicting writes, retries, lost ACKs and transport failures.
2. Verify that delete markers, current/noncurrent generations, soft deletion, lifecycle, retention bypass, privileged administration and recovery cannot replace or conceal historical signed receipts.
3. Independently witness provider version/generation identity with a monotonic append-only authority outside the object-store administrator's control.
4. Exercise real-provider read-back with authenticated transport and complete signature checks.
5. For Ceph, prove atomic `If-None-Match` behavior for the selected RGW release/topology or supply a separately reviewed append-only/transactional alternative.
6. Review least privilege, retention and key custody; complete independent security sign-off and all existing G03–G14, ARCH-01/02, CKPT-01, SECRET-01 gates.

Passing Maven tests confirms only the offline protocol contract and existing synthetic CI. It cannot demonstrate service-level WORM, durability or independent custody.
