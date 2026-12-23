/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Unit;

import java.util.ArrayList;
import java.util.List;

/** Unit trees the planner and the summary stage are tested on. */
public final class SummaryTreePlannerFixtures {

    private SummaryTreePlannerFixtures() {
    }

    /** {@code count} one-page leaves under one parent {@code u1}. */
    public static List<Unit> flat(int count) {
        List<Unit> units = new ArrayList<>();
        units.add(new Unit("u1", null, 1, count, count * 1000L));
        for (int i = 1; i <= count; i++) {
            units.add(new Unit("u1." + i, "u1", i, i, 1000));
        }
        return units;
    }

    /**
     * A nested outline: three chapters of 2, 15 and 1 sections; the second
     * chapter's third section has 4 subsections. 2 + 14 + 4 + 1 = 21 leaves.
     */
    public static List<Unit> nested() {
        List<Unit> units = new ArrayList<>();
        int page = 1;
        units.add(new Unit("u1", null, 1, 2, 2000));
        units.add(new Unit("u1.1", "u1", page, page++, 1000));
        units.add(new Unit("u1.2", "u1", page, page++, 1000));
        units.add(new Unit("u2", null, 3, 21, 19_000));
        for (int s = 1; s <= 15; s++) {
            if (s == 3) {
                units.add(new Unit("u2.3", "u2", page, page + 3, 4000));
                for (int t = 1; t <= 4; t++) {
                    units.add(new Unit("u2.3." + t, "u2.3", page, page++, 1000));
                }
            } else {
                units.add(new Unit("u2." + s, "u2", page, page++, 1000));
            }
        }
        units.add(new Unit("u3", null, page, page, 1000));
        return units;
    }

}
