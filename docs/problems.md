# Problem types

Every error response is an RFC 7807 `application/problem+json` document. Its `type` is one of the URIs below
(`https://github.com/ZurabVanishvili/double-entry-ledger/blob/main/docs/problems.md#<slug>`); clients should branch
on `type`, never on `title` or `detail`. Defined in
[ProblemType.java](../src/main/java/io/github/zurabvanishvili/ledger/common/ProblemType.java).

| Slug | Status | Meaning | Extra properties | Retry? |
|---|---|---|---|---|
| <a id="validation-failed"></a>`validation-failed` | 400 | Request fields or parameters are invalid (also unknown ISO 4217 code, malformed Idempotency-Key) | `errors[]` (`field`, `message`) | no, fix the request |
| <a id="malformed-request"></a>`malformed-request` | 400 | Body is not valid JSON for the endpoint, or a cursor/parameter cannot be parsed | | no |
| <a id="idempotency-key-missing"></a>`idempotency-key-missing` | 400 | `POST /transfers` and `POST /holds` require an `Idempotency-Key` header | | no |
| <a id="idempotency-key-reused"></a>`idempotency-key-reused` | 409 | The key was already used for a different request body | `idempotencyKey` | no, use a new key |
| <a id="account-not-found"></a>`account-not-found` | 404 | | `accountId` | no |
| <a id="transfer-not-found"></a>`transfer-not-found` | 404 | | | no |
| <a id="hold-not-found"></a>`hold-not-found` | 404 | | | no |
| <a id="currency-mismatch"></a>`currency-mismatch` | 422 | An account's currency differs from the request currency; FX is out of scope | `accountId`, `accountCurrency`, `requestCurrency` | no |
| <a id="same-account"></a>`same-account` | 422 | Source and destination are the same account | | no |
| <a id="insufficient-funds"></a>`insufficient-funds` | 422 | Available balance (ledger balance minus active holds) is too low | `accountId`, `available`, `requested` | yes, after funds arrive (same key is fine: failures are not recorded) |
| <a id="hot-account-hold-not-supported"></a>`hot-account-hold-not-supported` | 422 | Holds cannot reserve on a sharded account | | no |
| <a id="capture-exceeds-hold"></a>`capture-exceeds-hold` | 422 | Capture amount is larger than the held amount | `heldAmount`, `requested` | no |
| <a id="hold-not-active"></a>`hold-not-active` | 409 | Hold was already captured, voided or expired | `status` | no |
| <a id="hold-expired"></a>`hold-expired` | 409 | Hold is past its deadline (the sweeper will release it) | | no |
| <a id="already-reversed"></a>`already-reversed` | 409 | A transfer can be reversed once | `reversalTransactionId` | no |
| <a id="reconciliation-not-run"></a>`reconciliation-not-run` | 404 | No reconciliation run exists yet | | after `POST /reconciliation/run` |
| <a id="concurrency-conflict"></a>`concurrency-conflict` | 503 | The transaction was aborted by concurrent updates on every retry | `Retry-After` header | yes, same Idempotency-Key |
| <a id="storage-unavailable"></a>`storage-unavailable` | 503 | No database connection (pool exhausted, connection lost, database restarting); nothing was applied, or the outcome is unknown if the connection dropped during COMMIT | `Retry-After` header | yes, **same** Idempotency-Key, which resolves an unknown outcome |
| <a id="internal-error"></a>`internal-error` | 500 | Unexpected failure; the transaction rolled back | | yes, same Idempotency-Key |
