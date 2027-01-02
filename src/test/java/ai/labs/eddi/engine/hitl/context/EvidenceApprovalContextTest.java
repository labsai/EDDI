/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.context;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.Claim;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.ClaimStatus;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.Source;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.SourceKind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EvidenceApprovalContextTest {

    @Test
    @SuppressWarnings("unchecked")
    void sheetsBecomeListsOfClaimsAndSources() {
        var sheet = new EvidenceSheet();
        sheet.setId("s1");
        sheet.setTitle("Budget");
        var source = new Source("https://example.org", null, "Ministry", SourceKind.PRIMARY, "2026-12-28", null, "3.2 %", null);
        sheet.getClaims().add(new Claim("c1", "3.2 %", ClaimStatus.CONFIRMED, List.of(source), null, null, null, 0));

        Map<String, Object> rendered = GroupApprovalContextRenderer.evidence(List.of(sheet)).getFirst();

        var claim = ((List<Map<String, Object>>) rendered.get("claims")).getFirst();
        assertEquals("CONFIRMED", claim.get("status"));
        assertEquals("Ministry", ((List<Map<String, Object>>) claim.get("sources")).getFirst().get("publisher"));
    }
}
