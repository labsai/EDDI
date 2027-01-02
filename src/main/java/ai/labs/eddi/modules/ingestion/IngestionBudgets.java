/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.engine.pricing.SpendEvent;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.modules.llm.pricing.ModelPriceResolver;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * The windows an ingestion source's embedding spend is held to, besides the
 * calendar month and the tenant's budget the pipeline already enforces: the
 * dollar ceilings on one run chain ({@code settings.maxCostPerRunUsd}) and on
 * one UTC day ({@code settings.maxCostPerDayUsd}), and Google Drive's daily
 * unit ceiling ({@code googleDrive.maxQuotaUnitsPerDay}).
 *
 * <h2>One price, one spend</h2> This class prices nothing and records no month:
 * the embedding price is the pipeline's ({@code costPerMillionTokens}, else the
 * model price catalog), and what a document cost is what the pipeline's
 * {@code charge} computes once the provider has answered, whose month-to-date
 * counter and tenant charge are untouched. The ledger here keeps only the
 * counters the other windows need, shared by every node, and settles its
 * reservations at that same figure.
 *
 * <h2>Windows</h2> A daily ceiling is per source and per UTC calendar day. A
 * run ceiling is per <em>chain</em>: a run and the continuations that drain
 * what it queued, keyed by the run that started the chain, so a continuation
 * does not start the ceiling afresh. Both live in {@link IIngestionBudgetStore}
 * and are reserved before a call is made, so two nodes cannot spend the last of
 * a window twice.
 */
@ApplicationScoped
public class IngestionBudgets {

    private static final Logger LOGGER = Logger.getLogger(IngestionBudgets.class);

    /** The ledger counts dollars in millionths. */
    static final long MICROS_PER_USD = 1_000_000L;

    /**
     * How long a run chain's counter is kept after its last reservation: one wait
     * for a monthly ceiling, 31 days, with room for the run that resumes it. A
     * chain that reserves nothing for longer starts over.
     */
    static final Duration RUN_CHAIN_RETENTION = Duration.ofDays(45);

    static final String USD = "usd";
    static final String DRIVE_UNITS = "driveUnits";

    private final IIngestionBudgetStore store;

    @Inject
    TenantQuotaService tenantQuotaService;

    @Inject
    SpendSinks spendSinks;

    @Inject
    public IngestionBudgets(IIngestionBudgetStore store) {
        this.store = store;
    }

    /** Budgets over {@code store}, reporting nothing to a spend sink. */
    public static IngestionBudgets local(IIngestionBudgetStore store) {
        return new IngestionBudgets(store);
    }

    // === the price ===

    /**
     * The embedding price in USD per million tokens: the source's own
     * {@code costPerMillionTokens}, else the model price catalog's input price for
     * the knowledge base's embedding model, else null — unpriced. The one rule the
     * pipeline's monthly ceiling, the run and day ceilings and the save-time check
     * all read.
     */
    public static Double pricePerMillionTokens(RagConfiguration knowledgeBase, IngestionSource source) {
        Double price = source == null ? null : source.settings().getCostPerMillionTokens();
        if (ConfiguredPrices.isOutOfRange(price)) {
            // Stored before the range was checked: not set, as everywhere else. The source
            // names it in the log when it runs (validateStored).
            price = null;
        }
        if (price == null && knowledgeBase != null) {
            String provider = knowledgeBase.getEmbeddingProvider() == null
                    ? "openai"
                    : knowledgeBase.getEmbeddingProvider().trim();
            String model = IngestionPipeline.embeddingModelName(knowledgeBase);
            if (model == null || model.isBlank()) {
                // The model the factory builds when the parameters name none.
                model = EmbeddingParameters.defaultModel(provider);
            }
            price = model == null || model.isBlank()
                    ? null
                    : ModelPriceResolver.resolve(provider, model)
                            .map(ModelPriceEntry::inputPricePer1M).orElse(null);
        }
        // A catalog entry that is not a price prices nothing, rather than turning every
        // cost into NaN.
        return price != null && price >= 0 && price <= ConfiguredPrices.CEILING_PER_1M_TOKENS ? price : null;
    }

    /**
     * Why a run or day dollar ceiling of {@code knowledgeBase} cannot be enforced,
     * or null when every one can: a ceiling on spend nothing prices would let
     * everything through.
     */
    public static String findUnpricedBudget(RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return null;
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            if (source != null && source.settings().hasDollarBudget()
                    && pricePerMillionTokens(knowledgeBase, source) == null) {
                return unpricedMessage(knowledgeBase, source);
            }
        }
        return null;
    }

    /**
     * Refuses a knowledge base with a run or day dollar ceiling nothing prices —
     * the check every write of a knowledge base runs (the REST store and a ZIP
     * import).
     *
     * @throws IllegalArgumentException
     *             naming the source and what would price it
     */
    public static void requirePricedBudgets(RagConfiguration knowledgeBase) {
        String problem = findUnpricedBudget(knowledgeBase);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    static String unpricedMessage(RagConfiguration knowledgeBase, IngestionSource source) {
        List<String> tooHigh = new ArrayList<>();
        ConfiguredPrices.checkTokenPrice(source.settings().getCostPerMillionTokens(), "settings.costPerMillionTokens", tooHigh);
        if (!tooHigh.isEmpty()) {
            return "Ingestion source '" + source.getName() + "' sets a dollar budget (maxCostPerRunUsd or maxCostPerDayUsd), but its own price "
                    + "is not used and the model price catalog has none for the embedding model (provider '"
                    + knowledgeBase.getEmbeddingProvider() + "'): " + tooHigh.getFirst();
        }
        return "Ingestion source '" + source.getName() + "' sets a dollar budget (maxCostPerRunUsd or "
                + "maxCostPerDayUsd), but nothing prices its embedding: set settings.costPerMillionTokens, or give "
                + "the embedding model an input price in the model price catalog (provider '"
                + knowledgeBase.getEmbeddingProvider() + "')";
    }

    // === windows ===

    /** When the UTC day that holds {@code now} is over. */
    public static Instant dayEnd(Instant now) {
        return LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    static String dayKey(String sourceKey, String budget, Instant now) {
        return sourceKey + "|" + budget + "|day|" + LocalDate.ofInstant(now, ZoneOffset.UTC);
    }

    static String runKey(String sourceKey, String chainId) {
        return sourceKey + "|" + USD + "|run|" + chainId;
    }

    static long micros(double usd) {
        if (!(usd > 0) || !Double.isFinite(usd)) {
            return 0L;
        }
        // Rounded up, so a charge never reads as smaller than it was.
        return Math.max(1L, (long) Math.ceil(usd * MICROS_PER_USD));
    }

    static long limitMicros(double usd) {
        return (long) Math.floor(usd * MICROS_PER_USD + 1e-6);
    }

    // === reservations ===

    /**
     * A reservation: the counter it was taken from, so it is settled there even
     * after midnight.
     */
    public record Reservation(String budgetKey, long amount, Instant expiresAt) {
        static final Reservation NONE = new Reservation(null, 0L, null);
    }

    /**
     * Reserves {@code usd} of {@code sourceKey}'s daily dollar ceiling.
     *
     * @return the reservation, or empty when it does not fit in what is left of the
     *         day
     */
    public Optional<Reservation> reserveDailyUsd(String sourceKey, double usd, double limitUsd, Instant now) {
        return reserve(dayKey(sourceKey, USD, now), usd, limitUsd, dayEnd(now));
    }

    /**
     * Reserves {@code usd} of the run ceiling of the chain started by run
     * {@code chainId}.
     */
    public Optional<Reservation> reserveRunUsd(String sourceKey, String chainId, double usd, double limitUsd,
                                               Instant now) {
        return reserve(runKey(sourceKey, chainId), usd, limitUsd, now.plus(RUN_CHAIN_RETENTION));
    }

    private Optional<Reservation> reserve(String key, double usd, double limitUsd, Instant expiresAt) {
        long amount = micros(usd);
        if (amount == 0) {
            return Optional.of(Reservation.NONE);
        }
        return store.reserve(key, amount, limitMicros(limitUsd), expiresAt)
                ? Optional.of(new Reservation(key, amount, expiresAt))
                : Optional.empty();
    }

    /** Hands back a reservation whose call was not made after all. */
    public void release(Reservation reservation) {
        if (reservation == null) {
            return;
        }
        settle(reservation, 0L);
    }

    /**
     * Settles a reservation at what was actually spent, {@code spentMicros}: the
     * rest goes back, and spend beyond the reservation — a provider that reported
     * more tokens than estimated — is added whatever the ceiling, since it was
     * paid.
     */
    public void settle(Reservation reservation, long spentMicros) {
        if (reservation == null || reservation.budgetKey() == null) {
            return;
        }
        long difference = spentMicros - reservation.amount();
        try {
            if (difference < 0) {
                store.release(reservation.budgetKey(), -difference);
            } else if (difference > 0) {
                store.reserve(reservation.budgetKey(), difference, Long.MAX_VALUE, reservation.expiresAt());
            }
        } catch (RuntimeException e) {
            // A failed release leaves the window reading as more spent than it was: the
            // safe direction. A failed top-up under-reads it by the difference.
            LOGGER.warnf(e, "Could not settle an ingestion budget reservation of %s",
                    LogSanitizer.sanitize(reservation.budgetKey()));
        }
    }

    /** Whether {@code sourceKey}'s daily dollar ceiling is spent. */
    public boolean dailyUsdSpent(String sourceKey, double limitUsd, Instant now) {
        return store.spent(dayKey(sourceKey, USD, now)) >= limitMicros(limitUsd);
    }

    /** Whether the run ceiling of the chain started by {@code chainId} is spent. */
    public boolean runUsdSpent(String sourceKey, String chainId, double limitUsd) {
        return store.spent(runKey(sourceKey, chainId)) >= limitMicros(limitUsd);
    }

    /** What {@code sourceKey} has spent of today's dollars. */
    public double spentTodayUsd(String sourceKey, Instant now) {
        return store.spent(dayKey(sourceKey, USD, now)) / (double) MICROS_PER_USD;
    }

    // === Drive units per day ===

    /**
     * Reserves {@code units} of {@code sourceKey}'s daily Google Drive ceiling.
     * Units are not handed back: Drive counts a request whether or not it succeeds.
     */
    public boolean reserveDriveUnits(String sourceKey, long units, long limit, Instant now) {
        return store.reserve(dayKey(sourceKey, DRIVE_UNITS, now), units, limit, dayEnd(now));
    }

    // === the spend sinks ===

    /**
     * Reports spend that already happened to the spend sinks, as Dream and
     * conversation titles are. Never throws: the embedding already happened.
     *
     * @param detail
     *            {@code rag:<knowledge base id>:<source id>}
     */
    public void reportSpend(String tenantId, String detail, double usd, long inputTokens) {
        if (!(usd > 0) || !Double.isFinite(usd) || spendSinks == null) {
            return;
        }
        try {
            spendSinks.fire(new SpendEvent(tenantId, null, null, null, null, null, null,
                    SpendEvent.Kind.INGESTION, detail, usd, 0, inputTokens, 0, Instant.now()));
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not report the ingestion spend of %s", LogSanitizer.sanitize(detail));
        }
    }
}
