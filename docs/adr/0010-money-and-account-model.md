# 0010. Money as signed minor units; CUSTOMER and SYSTEM accounts; one currency per account, no FX

Status: accepted

## Context

The account model must express "a customer cannot spend money they do not have" while still allowing money to
enter and leave the ledger, and it must make floating-point rounding impossible.

## Decision

- **Amounts** are `BIGINT` minor units with an ISO 4217 code (`CHAR(3)`, validated against `java.util.Currency`).
  Never `double`, never `NUMERIC` with scale games. The API takes and returns integers.
- **Sign convention**: a posting's amount is signed from the account's point of view: positive increases the
  account's balance, negative decreases it. A transfer of X from A to B is `A: -X, B: +X`; every transaction sums
  to zero per currency.
- **Two account types** instead of a full chart of accounts:
  - `CUSTOMER`: may never go below zero available balance (database CHECK);
  - `SYSTEM`: funding, settlement, fee accounts; may go negative, because their balance is the mirror image of
    customer money (funding a customer with 100 leaves the funding account at -100).
- **One currency per account**, immutable. A movement between accounts of different currencies is rejected with
  `422 currency-mismatch` before any lock is taken, and the composite foreign key makes it impossible in the database.
- **FX is out of scope.** A conversion would be two balanced journal transactions through per-currency FX
  accounts plus a rate source and rounding policy; none of that is modelled.

## Consequences

- Debit/credit terminology and normal balances (asset vs liability) are not exposed; the sign convention is simpler
  for API clients and sufficient for a customer-balance ledger. A general-ledger export would map CUSTOMER accounts
  to liabilities and SYSTEM accounts to their GL categories.
- `BIGINT` minor units cover about 9.2e16 major units in a 2-decimal currency; currencies with 3 decimals or
  crypto-asset precision would need a per-currency exponent (not implemented).

## Rejected alternatives

- **Asset/liability/equity/revenue/expense types with normal balances.** Correct accounting, but more surface than
  the decisions this project is about; the two-type model keeps the overdraft rule enforceable with one CHECK.
- **NUMERIC(19,4).** Invites fractional cents and rounding decisions in SQL; minor units make rounding an explicit
  application concern at the edges (where FX would live).
