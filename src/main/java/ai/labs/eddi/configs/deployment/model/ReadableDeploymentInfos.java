/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment.model;

import java.util.AbstractList;
import java.util.List;

/**
 * The result of a lenient deployment read: the records it could read, carrying
 * the rows that same read met and left out because this release cannot read
 * them.
 * <p>
 * The skipped rows travel with the read that found them rather than being
 * sampled afterwards from state the storage shares between reads: a concurrent
 * read could change that state between the caller's read and its use of the
 * result.
 */
public final class ReadableDeploymentInfos extends AbstractList<DeploymentInfo> {

    /**
     * A row the read left out, with its stored (raw) environment and status: the
     * environment may not be one this release knows, and the status may be null or
     * unknown. Agent id and version are always readable.
     */
    public record SkippedRow(String environment, String agentId, int agentVersion, String status) {

        /** {@code environment/agentId/version}, with the stored environment name. */
        public String key() {
            return environment + "/" + agentId + "/" + agentVersion;
        }

        /** {@code agentId/version}: what the row is about, in any environment. */
        public String agentVersionKey() {
            return agentId + "/" + agentVersion;
        }

        boolean isDeployed() {
            return DeploymentInfo.DeploymentStatus.deployed.name().equals(status);
        }

        /**
         * Whether the row may be {@code deployed}: its status is {@code deployed}, or
         * one this release cannot read. A row with another known status is not.
         */
        public boolean mayBeDeployed() {
            if (isDeployed()) {
                return true;
            }
            for (DeploymentInfo.DeploymentStatus known : DeploymentInfo.DeploymentStatus.values()) {
                if (known.name().equals(status)) {
                    return false;
                }
            }
            return true;
        }
    }

    private final List<DeploymentInfo> infos;
    private final List<SkippedRow> skippedRows;

    public ReadableDeploymentInfos(List<DeploymentInfo> infos, List<SkippedRow> skippedRows) {
        this.infos = List.copyOf(infos);
        this.skippedRows = List.copyOf(skippedRows);
    }

    @Override
    public DeploymentInfo get(int index) {
        return infos.get(index);
    }

    @Override
    public int size() {
        return infos.size();
    }

    /** Every row this read left out, whatever its status. */
    public List<SkippedRow> skippedRows() {
        return skippedRows;
    }

    /**
     * The {@code deployed} rows this read left out, as
     * {@code environment/agentId/version}, sorted.
     */
    public List<String> unreadableDeployedRows() {
        return skippedRows.stream().filter(SkippedRow::isDeployed).map(SkippedRow::key).sorted().toList();
    }

    /**
     * The rows the read that returned {@code infos} left out; empty for a list from
     * a read that never leaves a row out.
     */
    public static List<SkippedRow> skippedRowsOf(List<DeploymentInfo> infos) {
        return infos instanceof ReadableDeploymentInfos readable ? readable.skippedRows() : List.of();
    }

    /**
     * The {@code deployed} rows the read that returned {@code infos} left out;
     * empty for a list from a read that never leaves a row out.
     */
    public static List<String> unreadableDeployedRowsOf(List<DeploymentInfo> infos) {
        return infos instanceof ReadableDeploymentInfos readable ? readable.unreadableDeployedRows() : List.of();
    }
}
