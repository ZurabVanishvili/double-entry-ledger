package io.github.zurabvanishvili.ledger.transfers;

import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** What the balance rows' reserved amounts must equal: the sum of active holds per payer. */
@Service
public class HoldAudit {

    private final HoldRepository holds;

    HoldAudit(HoldRepository holds) {
        this.holds = holds;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, Long> activeHoldAmountsByPayer() {
        return holds.activeAmountsByPayer();
    }
}
