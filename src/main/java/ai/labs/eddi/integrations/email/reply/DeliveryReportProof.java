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
 * customers of a provider. Below a domain known to be shared
 * ({@code contoso.onmicrosoft.com}) and at a mailbox service only the whole
 * name counts.</li>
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
    private static final Map<String, List<String>> PROVIDER_DOMAINS = Map.of("gmail.com", List.of("googlemail.com", "google.com"), "zoho.com",
            List.of("mail.zoho.com"), "zoho.eu", List.of("mail.zoho.eu"));

    /** An IP address, or a name without a dot. */
    private static final Pattern NO_DOMAIN = Pattern.compile("[^.]*|.*:.*|(?:.*\\.)?\\d+\\.?");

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
                || sender.group("exchange") != null && isMailboxService(reporting)) {
            return failed -> false;
        }
        // A signature may align with the From by the organisational domain alone, so
        // its
        // own domain is held to the same rule.
        String signer = report.authentication().signingDomain();
        Predicate<String> reports = other -> belongsWith(domain, other) && belongsWith(signer, other);
        boolean trusted = isProvider(domain, settings.smtpHost()) && isProvider(signer, settings.smtpHost())
                || reports.test(domainOf(settings.address())) || settings.trustedBounceDomains().stream().anyMatch(reports);
        return failed -> trusted || reports.test(domainOf(failed));
    }

    /**
     * Whether a domain is the provider's own: its organisational domain, a name
     * between that and its SMTP host, or one of {@link #PROVIDER_DOMAINS}. A name
     * beside the host may be a customer's.
     */
    private static boolean isProvider(String domain, String smtpHost) {
        if (domain == null || smtpHost == null || NO_DOMAIN.matcher(smtpHost.strip()).matches()) {
            return false;
        }
        String provider = organizationalDomain(smtpHost);
        if (provider.isEmpty()) {
            return false;
        }
        String name = plain(domain);
        return name.equals(provider) || PROVIDER_DOMAINS.getOrDefault(provider, List.of()).contains(name)
                || !isMailboxService(provider) && provider.equals(organizationalDomain(name)) && ("." + plain(smtpHost)).endsWith("." + name);
    }

    private static boolean isMailboxService(String organisation) {
        return MAILBOX_SERVICES.contains(organisation.split("\\.")[0]);
    }

    /** Whether one domain is the other or below it, within one organisation. */
    private static boolean belongsWith(String domain, String other) {
        if (domain == null || other == null || !organisation(domain).equals(organisation(other))) {
            return false;
        }
        String one = plain(domain);
        String two = plain(other);
        return one.equals(two) || !isMailboxService(organisation(one)) && (one.endsWith("." + two) || two.endsWith("." + one));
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
