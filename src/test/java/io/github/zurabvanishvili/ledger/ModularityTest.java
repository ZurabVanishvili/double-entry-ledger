package io.github.zurabvanishvili.ledger;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

/**
 * Fails the build if a module reaches into another module's internals or the modules form a cycle, and writes the
 * generated module diagrams (PlantUML) and canvases to target/spring-modulith-docs (copied into docs/modules).
 */
class ModularityTest {

    private final ApplicationModules modules = ApplicationModules.of(LedgerApplication.class);

    @Test
    void module_boundaries_are_respected() {
        modules.verify();
    }

    @Test
    void writes_module_documentation() {
        new Documenter(modules)
                .writeModulesAsPlantUml()
                .writeIndividualModulesAsPlantUml()
                .writeModuleCanvases();
    }
}
