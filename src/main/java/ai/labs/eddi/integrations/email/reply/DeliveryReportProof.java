/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.PublicSuffixList;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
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
 * {@code trustedBounceDomains}. A domain belongs with another when it is the
 * same, above it or below it ({@code mx.supplier.com} and
 * {@code supplier.com}): two names side by side below one domain may be two
 * customers of a provider. The SMTP provider's servers do write from such
 * names, so there the organisational domain counts; below a domain known to be
 * shared ({@code contoso.onmicrosoft.com}) always the whole name.</li>
 * </ul>
 */
public final class DeliveryReportProof {

    private static final Pattern MAIL_SYSTEM = Pattern.compile("mailer-daemon|postmaster|(?<exchange>microsoftexchange[0-9a-f]{32})");

    /**
     * Providers that give each customer a name below one domain that the public
     * suffix list does not have: two such names are two organisations.
     */
    private static final Set<String> SHARED_DOMAINS = Set.of("onmicrosoft.com", "onmicrosoft.us", "onmicrosoft.de", "onmschina.cn", "mailgun.org",
            "sendgrid.net", "sparkpostmail.com", "mandrillapp.com", "mtasv.net", "mailersend.net", "mlsender.net", "hubspotemail.net");

    /**
     * Services where anybody can open a mailbox, by the first part of their domain.
     * No Exchange server of an organisation writes from there, and the long name of
     * one could be anybody's address.
     */
    private static final Set<String> MAILBOX_SERVICES = Set.of("outlook", "hotmail", "live", "msn", "gmail", "googlemail", "yahoo", "ymail", "aol",
            "icloud", "me", "mac", "gmx", "web", "mail", "proton", "protonmail", "zoho", "yandex", "t-online", "freenet", "qq", "163", "126", "naver",
            "laposte", "libero", "fastmail", "tutanota");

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
        if (!report.authentication().isAuthenticated() || at <= 0) {
            return failed -> false;
        }
        String domain = plain(address.substring(at + 1));
        String reporting = organisation(domain);
        Matcher sender = MAIL_SYSTEM.matcher(address.substring(0, at).toLowerCase(Locale.ROOT));
        if (reporting.isEmpty() || !sender.matches()
                || sender.group("exchange") != null && MAILBOX_SERVICES.contains(reporting.split("\\.")[0])) {
            return failed -> false;
        }
        // A signature may align with the From by the organisational domain alone, so
        // its
        // own domain is held to the same rule.
        String signer = report.authentication().signingDomain();
        Predicate<String> reports = other -> belongsWith(domain, other) && belongsWith(signer, other);
        String provider = organizationalDomain(settings.smtpHost());
        boolean trusted = reporting.equals(organisation(signer))
                && (reporting.equals(provider) || PROVIDER_DOMAINS.getOrDefault(provider, List.of()).contains(reporting))
                || reports.test(domainOf(settings.address())) || settings.trustedBounceDomains().stream().anyMatch(reports);
        return failed -> trusted || reports.test(domainOf(failed));
    }

    /** Whether one domain is the other or below it, within one organisation. */
    private static boolean belongsWith(String domain, String other) {
        if (domain == null || other == null || !organisation(domain).equals(organisation(other))) {
            return false;
        }
        String one = plain(domain);
        String two = plain(other);
        return one.equals(two) || one.endsWith("." + two) || two.endsWith("." + one);
    }

    private static String plain(String domain) {
        return domain.strip().toLowerCase(Locale.ROOT);
    }

    private static String domainOf(String address) {
        return address == null ? null : address.substring(address.lastIndexOf('@') + 1);
    }

    /** What identifies the organisation behind a domain, or an empty string. */
    private static String organisation(String domain) {
        String organisation = organizationalDomain(domain);
        return SHARED_DOMAINS.contains(organisation) ? plain(domain) : organisation;
    }

    private static String organizationalDomain(String domain) {
        if (domain == null || domain.isBlank()) {
            return "";
        }
        String organisation = PublicSuffixList.bundled().organizationalDomain(domain);
        return organisation == null ? "" : organisation;
    }
}
