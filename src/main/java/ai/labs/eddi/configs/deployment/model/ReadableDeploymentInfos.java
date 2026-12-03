/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment.model;

import java.util.AbstractList;
import java.util.List;

/**
 * The result of a lenient deployment read: the records it could read, carrying
 * the {@code deployed} records that same read met and left out because this
 * release cannot read them, as {@code environment/agentId/version} with the
 * stored environment name.
 * <p>
 * The skipped rows travel with the read that found them rather than being
 * sampled afterwards from state the storage shares between reads: a concurrent
 * read could change that state between the sweep's read and its health update,
 * and a sweep that skipped a row would then be reported as a clean one.
 */
public final class ReadableDeploymentInfos extends AbstractList<DeploymentInfo> {

    private final List<DeploymentInfo> infos;
    private final List<String> unreadableDeployedRows;

    public ReadableDeploymentInfos(List<DeploymentInfo> infos, List<String> unreadableDeployedRows) {
        this.infos = List.copyOf(infos);
        this.unreadableDeployedRows = unreadableDeployedRows.stream().sorted().toList();
    }

    @Override
    public DeploymentInfo get(int index) {
        return infos.get(index);
    }

    @Override
    public int size() {
        return infos.size();
    }

    /** The {@code deployed} rows this read left out, sorted. */
    public List<String> unreadableDeployedRows() {
        return unreadableDeployedRows;
    }

    /**
     * The {@code deployed} rows the read that returned {@code infos} left out;
     * empty for a list from a read that never leaves a row out.
     */
    public static List<String> unreadableDeployedRowsOf(List<DeploymentInfo> infos) {
        return infos instanceof ReadableDeploymentInfos readable ? readable.unreadableDeployedRows() : List.of();
    }
}
