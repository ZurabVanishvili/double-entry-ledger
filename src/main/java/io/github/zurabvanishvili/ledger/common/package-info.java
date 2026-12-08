/**
 * Shared kernel: problem types, the API exception, the global ProblemDetail handler, the correlation id filter and
 * the transient-failure retry used by every module that writes to the ledger.
 */
@org.springframework.modulith.ApplicationModule(type = org.springframework.modulith.ApplicationModule.Type.OPEN)
package io.github.zurabvanishvili.ledger.common;
