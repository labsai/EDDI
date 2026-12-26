/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.PublicSuffixList;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Whether a delivery report comes from somebody who can know that a mail to an
 * address failed. Such a report stops all further mail to that address, and
 * anyone can write one, so it is believed only when
 * <ul>
 * <li>it is authenticated (an aligned DKIM pass),</li>
 * <li>its sender is the mail system rather than a person
 * ({@code mailer-daemon}, {@code postmaster}, Exchange's own address), and</li>
 * <li>that sender's domain belongs with the address's own domain, with the
 * integration's mailbox or its SMTP provider, or is one of the
 * {@code trustedBounceDomains}. Domains are compared by their organisational
 * domain.</li>
 * </ul>
 */
public final class DeliveryReportProof {

    private static final Pattern MAIL_SYSTEM = Pattern.compile("mailer-daemon|postmaster|microsoftexchange[0-9a-f]{32}");

    /**
     * Providers whose reports carry another domain than their mail server's name.
     */
    private static final Map<String, List<String>> PROVIDER_DOMAINS = Map.of("gmail.com", List.of("googlemail.com", "google.com"));

    private DeliveryReportProof() {
    }

    /**
     * For which failed addresses this report is believed.
     *
     * @param report
     *            the mail with its authentication result
     */
    public static Predicate<String> of(InboundMail report, EmailChannelSettings settings) {
        MailAddress from = report.from();
        String address = from == null ? null : from.address();
        int at = address == null ? -1 : address.lastIndexOf('@');
        if (!report.authentication().isAuthenticated() || at <= 0
                || !MAIL_SYSTEM.matcher(address.substring(0, at).toLowerCase(Locale.ROOT)).matches()) {
            return failed -> false;
        }
        String reporting = organisation(address.substring(at + 1));
        Set<String> trusted = new LinkedHashSet<>();
        settings.trustedBounceDomains().forEach(domain -> trusted.add(organisation(domain)));
        trusted.add(organisation(domainOf(settings.address())));
        String provider = organisation(settings.smtpHost());
        trusted.add(provider);
        trusted.addAll(PROVIDER_DOMAINS.getOrDefault(provider, List.of()));
        return failed -> !reporting.isEmpty() && (trusted.contains(reporting) || reporting.equals(organisation(domainOf(failed))));
    }

    private static String domainOf(String address) {
        return address == null ? null : address.substring(address.lastIndexOf('@') + 1);
    }

    /** The organisational domain, or an empty string for none. */
    private static String organisation(String domain) {
        if (domain == null || domain.isBlank()) {
            return "";
        }
        String organisation = PublicSuffixList.bundled().organizationalDomain(domain);
        return organisation == null ? "" : organisation;
    }
}
