import { useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { KeyRound, type LucideIcon, Mailbox, UserRound, UserRoundKey } from "lucide-react";
import { Input } from "@eddi/app-kit/components/ui/input";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { HeaderValueField } from "@/components/connections/header-value-field";
import { ValidationMessage } from "@/components/connections/validation-message";
import {
  ACCOUNT_CHECKS,
  isOAuthType,
  legalBindings,
  type ConnectionErrors,
} from "@eddi/app-kit/lib/connection-validation";
import { bindingLabel } from "@eddi/app-kit/lib/connection-labels";
import {
  CLIENT_ASSERTION_ALGORITHMS,
  THUMBPRINT_HEADERS,
  type Binding,
  type ConnectionConfiguration,
  type StaticAuth,
  type OAuthConfig,
  type SmimeSigningConfig,
} from "@eddi/app-kit/lib/api/connections";

/** The header an integrating system sends a caller-supplied credential in. */
const CALLER_CREDENTIAL_HEADER = "X-EDDI-Connection-Credential";

interface ConnectionCredentialFieldsProps {
  draft: ConnectionConfiguration;
  onPatchStatic: (patch: Partial<StaticAuth>) => void;
  onPatchOAuth: (patch: Partial<OAuthConfig>) => void;
  /** `SMIME_SIGNING` connections: the certificate and its password. */
  onPatchSmime?: (patch: Partial<SmimeSigningConfig>) => void;
  /**
   * Where the credential comes from, for the two auth types with a choice:
   * STATIC (shared, or handed over by the caller per request) and
   * OAUTH2_AUTHORIZATION_CODE (each user's own account, or a dedicated mailbox
   * an administrator links). Omitting the handler renders the current binding
   * without offering to change it.
   */
  onBindingChange?: (binding: Binding) => void;
  /** Only the errors this form should show yet — the caller decides when. */
  errors: ConnectionErrors;
  /** Distinguishes the wizard's copy of these fields from the editor's. */
  idPrefix: string;
  /** The wizard uses full-size labels; the editor's sections are denser. */
  dense?: boolean;
  readOnly?: boolean;
}

/**
 * The credential fields every connection needs, whichever surface is asking.
 *
 * The create wizard and the editor were two near-verbatim copies of this markup
 * — same order, same handlers, differing only in label size and id prefix. The
 * cost was not the duplication itself but that a change had to be found twice:
 * the backend adding a required field, or a validation key being renamed, fixes
 * one screen and leaves the other producing documents the backend refuses.
 *
 * What is NOT here is everything only the editor offers — scopes, extra
 * parameters, the client auth method, the discovery URL. Those are refinements
 * of a connection that already exists, and folding them in behind a `full` flag
 * would rebuild the copy-with-slight-variation this replaced.
 */
export function ConnectionCredentialFields({
  draft,
  onPatchStatic,
  onPatchOAuth,
  onPatchSmime,
  onBindingChange,
  errors,
  idPrefix,
  dense,
  readOnly,
}: ConnectionCredentialFieldsProps) {
  const { t } = useTranslation();
  // Suffixed so two instances on one page (never today, but the wizard and the
  // editor are one route change from meeting) cannot collide on ids.
  const unique = useId();
  const fieldId = (name: string) => `${idPrefix}-${name}-${unique}`;
  const labelClass = dense ? "text-xs font-medium" : "text-sm font-medium text-foreground";

  if (draft.authType === "SMIME_SIGNING") {
    return (
      <div className="space-y-4" data-testid={`${idPrefix}-smime-fields`}>
        <p className="text-xs text-muted-foreground">
          {t(
            "connections.smimeHint",
            "Store the certificate in the vault first: a base64 PKCS#12 (.p12/.pfx) keystore, or PEM text with the private key followed by the certificate chain. The certificate must be issued to the mailbox address that signs with it.",
          )}
        </p>
        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("smime-certificate")}>
            {t("connections.smimeCertificate", "Certificate and private key")}
          </label>
          <SecretKeyPicker
            id={fieldId("smime-certificate")}
            value={draft.smimeSigning?.certificate ?? ""}
            onChange={(certificate) => onPatchSmime?.({ certificate })}
            referenceOnly
            readOnly={readOnly || !onPatchSmime}
            aria-describedby={fieldId("smime-certificate-error")}
            aria-invalid={errors["smimeSigning.certificate"] !== undefined || undefined}
            testId={`${idPrefix}-smime-certificate`}
          />
          <ValidationMessage
            code={errors["smimeSigning.certificate"]}
            id={fieldId("smime-certificate-error")}
            testId={`${idPrefix}-smime-certificate-error`}
          />
        </div>
        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("smime-password")}>
            {t("connections.smimePassword", "Keystore or key password (optional)")}
          </label>
          <SecretKeyPicker
            id={fieldId("smime-password")}
            value={draft.smimeSigning?.password ?? ""}
            onChange={(password) => onPatchSmime?.({ password })}
            referenceOnly
            readOnly={readOnly || !onPatchSmime}
            aria-describedby={fieldId("smime-password-error")}
            testId={`${idPrefix}-smime-password`}
          />
          <ValidationMessage
            code={errors["smimeSigning.password"]}
            id={fieldId("smime-password-error")}
            testId={`${idPrefix}-smime-password-error`}
          />
        </div>
      </div>
    );
  }

  if (!isOAuthType(draft.authType)) {
    const callerSupplied =
      draft.authType === "STATIC" && draft.binding === "CALLER_SUPPLIED";
    return (
      <div className="space-y-4">
        {draft.authType === "STATIC" && (
          <BindingChooser
            authType="STATIC"
            value={draft.binding}
            onChange={onBindingChange}
            readOnly={readOnly}
            error={errors.binding}
            idPrefix={idPrefix}
            labelClass={labelClass}
          />
        )}

        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("header-name")}>
            {t("connections.headerName", "Header name")}
          </label>
          <Input
            id={fieldId("header-name")}
            data-testid={`${idPrefix}-header-name`}
            className="font-mono text-xs"
            dir="ltr"
            value={draft.staticAuth?.headerName ?? ""}
            onChange={(e) => onPatchStatic({ headerName: e.target.value })}
            placeholder="Authorization"
            readOnly={readOnly}
            aria-invalid={errors["staticAuth.headerName"] !== undefined || undefined}
            aria-describedby={fieldId("header-name-error")}
          />
          <ValidationMessage
            code={errors["staticAuth.headerName"]}
            id={fieldId("header-name-error")}
            testId={`${idPrefix}-header-name-error`}
          />
        </div>

        {callerSupplied ? (
          <CallerSuppliedNotice
            name={draft.name}
            headerName={draft.staticAuth?.headerName ?? ""}
            testId={`${idPrefix}-caller-supplied-header`}
          />
        ) : draft.authType === "STATIC" ? (
          <div className="space-y-1.5">
            {/* A span, not a label: the control it names is a group of two
                inputs, so it is wired with aria-labelledby. A <label> with no
                htmlFor would name nothing. */}
            <span id={fieldId("header-value-label")} className={`block ${labelClass}`}>
              {t("connections.headerValue", "Header value")}
            </span>
            <HeaderValueField
              labelledBy={fieldId("header-value-label")}
              id={fieldId("header-value")}
              value={draft.staticAuth?.valueTemplate ?? ""}
              onChange={(valueTemplate) => onPatchStatic({ valueTemplate })}
              error={errors["staticAuth.valueTemplate"]}
              readOnly={readOnly}
              testIdPrefix={`${idPrefix}-header-value`}
            />
          </div>
        ) : (
          <>
            <div className="space-y-1.5">
              <label className={labelClass} htmlFor={fieldId("username")}>
                {t("connections.username", "Username")}
              </label>
              <Input
                id={fieldId("username")}
                data-testid={`${idPrefix}-username`}
                value={draft.staticAuth?.username ?? ""}
                onChange={(e) => onPatchStatic({ username: e.target.value })}
                autoComplete="off"
                readOnly={readOnly}
                aria-invalid={errors["staticAuth.username"] !== undefined || undefined}
                aria-describedby={fieldId("username-error")}
              />
              <ValidationMessage
                code={errors["staticAuth.username"]}
                id={fieldId("username-error")}
                testId={`${idPrefix}-username-error`}
              />
            </div>
            <div className="space-y-1.5">
              <label className={labelClass} htmlFor={fieldId("password")}>
                {t("connections.password", "Password")}
              </label>
              <SecretKeyPicker
                id={fieldId("password")}
                value={draft.staticAuth?.passwordRef ?? ""}
                onChange={(passwordRef) => onPatchStatic({ passwordRef })}
                referenceOnly
                readOnly={readOnly}
                aria-describedby={fieldId("password-error")}
                testId={`${idPrefix}-password`}
              />
              <ValidationMessage
                code={errors["staticAuth.passwordRef"]}
                id={fieldId("password-error")}
                testId={`${idPrefix}-password-error`}
              />
            </div>
          </>
        )}
      </div>
    );
  }

  // Both signed-JWT shapes prove the client with a vaulted private key in place
  // of a client secret: the JWT bearer grant always, and the other OAuth types
  // when their client authentication is private_key_jwt.
  const jwtBearer = draft.authType === "OAUTH2_JWT_BEARER";
  const signsWithKey = jwtBearer || draft.oauth?.clientAuthMethod === "private_key_jwt";

  const mailbox = draft.authType === "OAUTH2_AUTHORIZATION_CODE" && draft.binding === "MAILBOX";

  return (
    <div className="space-y-4">
      {draft.authType === "OAUTH2_AUTHORIZATION_CODE" && (
        <BindingChooser
          authType="OAUTH2_AUTHORIZATION_CODE"
          value={draft.binding}
          onChange={onBindingChange}
          readOnly={readOnly}
          error={errors.binding}
          idPrefix={idPrefix}
          labelClass={labelClass}
        />
      )}
      {mailbox && (
        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("account-check")}>
            {t("connections.accountCheck", "Account check")}
          </label>
          <select
            id={fieldId("account-check")}
            data-testid={`${idPrefix}-account-check`}
            className="flex h-9 w-full rounded-lg border border-border bg-background px-3 font-mono text-xs"
            value={draft.oauth?.accountCheck ?? ""}
            onChange={(e) => onPatchOAuth({ accountCheck: e.target.value || null })}
            disabled={readOnly}
            aria-invalid={errors["oauth.accountCheck"] !== undefined || undefined}
            aria-describedby={fieldId("account-check-error")}
          >
            <option value="">{t("connections.accountCheckNone", "Choose how the mailbox is verified")}</option>
            {ACCOUNT_CHECKS.map((check) => (
              <option key={check} value={check}>
                {t("connections.accountCheckGoogle", "google-gmail-profile — the Gmail profile must be the mailbox")}
              </option>
            ))}
          </select>
          <p className="text-[11px] text-muted-foreground">
            {t(
              "connections.accountCheckHint",
              "When a mailbox is linked, and after every token refresh, {{productName}} reads the account from the Gmail API and refuses a grant whose account is not the mailbox. Add https://gmail.googleapis.com to the allowed origins.",
            )}
          </p>
          <ValidationMessage
            code={errors["oauth.accountCheck"]}
            id={fieldId("account-check-error")}
            testId={`${idPrefix}-account-check-error`}
          />
        </div>
      )}
      {draft.authType === "OAUTH2_AUTHORIZATION_CODE" && (
        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("authorization-url")}>
            {t("connections.authorizationUrl", "Authorization URL")}
          </label>
          <Input
            id={fieldId("authorization-url")}
            data-testid={`${idPrefix}-authorization-url`}
            className="font-mono text-xs"
            dir="ltr"
            value={draft.oauth?.authorizationUrl ?? ""}
            onChange={(e) => onPatchOAuth({ authorizationUrl: e.target.value })}
            placeholder="https://auth.example.com/authorize"
            readOnly={readOnly}
            aria-invalid={errors["oauth.authorizationUrl"] !== undefined || undefined}
            aria-describedby={fieldId("authorization-url-error")}
          />
          <p className="text-xs text-muted-foreground">
            {t(
              "connections.authorizationUrlHint",
              "Where people are sent to approve access.",
            )}
          </p>
          <ValidationMessage
            code={errors["oauth.authorizationUrl"]}
            id={fieldId("authorization-url-error")}
            testId={`${idPrefix}-authorization-url-error`}
          />
        </div>
      )}

      <div className="space-y-1.5">
        <label className={labelClass} htmlFor={fieldId("token-url")}>
          {t("connections.tokenUrl", "Token URL")}
        </label>
        <Input
          id={fieldId("token-url")}
          data-testid={`${idPrefix}-token-url`}
          className="font-mono text-xs"
          dir="ltr"
          value={draft.oauth?.tokenUrl ?? ""}
          onChange={(e) => onPatchOAuth({ tokenUrl: e.target.value })}
          placeholder="https://auth.example.com/oauth/token"
          readOnly={readOnly}
          aria-invalid={errors["oauth.tokenUrl"] !== undefined || undefined}
          aria-describedby={fieldId("token-url-error")}
        />
        <p className="text-xs text-muted-foreground">
          {t(
            "connections.credentialEndpointHint",
            "The client secret is sent here, so it must be https and its origin must be one the operator has allowlisted for credential endpoints.",
          )}
        </p>
        <ValidationMessage
          code={errors["oauth.tokenUrl"]}
          id={fieldId("token-url-error")}
          testId={`${idPrefix}-token-url-error`}
        />
      </div>

      <div className={dense ? "grid gap-4 sm:grid-cols-2" : "space-y-4"}>
        <div className="space-y-1.5">
          <label className={labelClass} htmlFor={fieldId("client-id")}>
            {jwtBearer
              ? t("connections.serviceAccountEmail", "Service account (issuer)")
              : t("connections.clientId", "Client ID")}
          </label>
          <Input
            id={fieldId("client-id")}
            data-testid={`${idPrefix}-client-id`}
            className="font-mono text-xs"
            dir="ltr"
            value={draft.oauth?.clientId ?? ""}
            onChange={(e) => onPatchOAuth({ clientId: e.target.value })}
            autoComplete="off"
            readOnly={readOnly}
            aria-invalid={errors["oauth.clientId"] !== undefined || undefined}
            aria-describedby={fieldId("client-id-error")}
          />
          {jwtBearer && (
            <p className="text-xs text-muted-foreground">
              {t(
                "connections.serviceAccountEmailHint",
                "e.g. agent@project.iam.gserviceaccount.com. Optional when the private key is a JSON key file, which names its own account.",
              )}
            </p>
          )}
          <ValidationMessage
            code={errors["oauth.clientId"]}
            id={fieldId("client-id-error")}
            testId={`${idPrefix}-client-id-error`}
          />
        </div>
        {signsWithKey ? (
          <div className="space-y-1.5">
            <label className={labelClass} htmlFor={fieldId("private-key")}>
              {t("connections.privateKey", "Private key")}
            </label>
            <SecretKeyPicker
              id={fieldId("private-key")}
              value={draft.oauth?.privateKey ?? ""}
              onChange={(privateKey) => onPatchOAuth({ privateKey })}
              referenceOnly
              readOnly={readOnly}
              aria-invalid={errors["oauth.privateKey"] !== undefined || undefined}
              aria-describedby={`${fieldId("private-key-hint")} ${fieldId("private-key-error")}`}
              testId={`${idPrefix}-private-key`}
            />
            <p id={fieldId("private-key-hint")} className="text-xs text-muted-foreground">
              {t(
                "connections.privateKeyHint",
                "A vault entry holding an unencrypted PKCS#8 PEM (BEGIN PRIVATE KEY) RSA key, or a whole Google service-account JSON key file. The key never leaves {{productName}}; only a short-lived signed assertion is sent.",
              )}
            </p>
            <ValidationMessage
              code={errors["oauth.privateKey"]}
              id={fieldId("private-key-error")}
              testId={`${idPrefix}-private-key-error`}
            />
          </div>
        ) : (
          <div className="space-y-1.5">
            <label className={labelClass} htmlFor={fieldId("client-secret")}>
              {t("connections.clientSecret", "Client secret")}
            </label>
            <SecretKeyPicker
              id={fieldId("client-secret")}
              value={draft.oauth?.clientSecret ?? ""}
              onChange={(clientSecret) => onPatchOAuth({ clientSecret })}
              referenceOnly
              readOnly={readOnly}
              aria-describedby={fieldId("client-secret-error")}
              testId={`${idPrefix}-client-secret`}
            />
            <ValidationMessage
              code={errors["oauth.clientSecret"]}
              id={fieldId("client-secret-error")}
              testId={`${idPrefix}-client-secret-error`}
            />
          </div>
        )}
      </div>

      {draft.oauth?.clientAuthMethod === "private_key_jwt" &&
        draft.authType !== "OAUTH2_JWT_BEARER" && (
          <div className={dense ? "grid gap-4 sm:grid-cols-2" : "space-y-4"}>
            <div className="space-y-1.5">
              <label className={labelClass} htmlFor={fieldId("certificate-thumbprint")}>
                {t("connections.certificateThumbprint", "Certificate thumbprint")}
              </label>
              <Input
                id={fieldId("certificate-thumbprint")}
                data-testid={`${idPrefix}-certificate-thumbprint`}
                className="font-mono text-xs"
                dir="ltr"
                value={draft.oauth?.certificateThumbprint ?? ""}
                onChange={(e) => onPatchOAuth({ certificateThumbprint: e.target.value })}
                autoComplete="off"
                readOnly={readOnly}
                aria-invalid={errors["oauth.certificateThumbprint"] !== undefined || undefined}
                aria-describedby={`${fieldId("certificate-thumbprint-hint")} ${fieldId("certificate-thumbprint-error")}`}
              />
              <p id={fieldId("certificate-thumbprint-hint")} className="text-xs text-muted-foreground">
                {t(
                  "connections.certificateThumbprintHint",
                  "Of the certificate uploaded to the identity provider — hex as the portal shows it, or base64url. Public, not a secret.",
                )}
              </p>
              <ValidationMessage
                code={errors["oauth.certificateThumbprint"]}
                id={fieldId("certificate-thumbprint-error")}
                testId={`${idPrefix}-certificate-thumbprint-error`}
              />
            </div>
            <div className="space-y-1.5">
              <label className={labelClass} htmlFor={fieldId("thumbprint-header")}>
                {t("connections.certificateThumbprintHeader", "Thumbprint header")}
              </label>
              <select
                id={fieldId("thumbprint-header")}
                data-testid={`${idPrefix}-thumbprint-header`}
                className="flex h-9 w-full rounded-lg border border-border bg-background px-3 font-mono text-xs"
                value={draft.oauth?.certificateThumbprintHeader ?? "x5t#S256"}
                onChange={(e) => onPatchOAuth({ certificateThumbprintHeader: e.target.value })}
                disabled={readOnly}
              >
                {THUMBPRINT_HEADERS.map((header) => (
                  <option key={header} value={header}>
                    {header === "x5t#S256"
                      ? t("connections.thumbprintS256", "x5t#S256 — SHA-256 (Entra default)")
                      : t("connections.thumbprintSha1", "x5t — SHA-1")}
                  </option>
                ))}
              </select>
            </div>
            <div className="space-y-1.5">
              <label className={labelClass} htmlFor={fieldId("assertion-algorithm")}>
                {t("connections.clientAssertionAlgorithm", "Signing algorithm")}
              </label>
              <select
                id={fieldId("assertion-algorithm")}
                data-testid={`${idPrefix}-assertion-algorithm`}
                className="flex h-9 w-full rounded-lg border border-border bg-background px-3 font-mono text-xs"
                value={draft.oauth?.clientAssertionAlgorithm ?? "RS256"}
                onChange={(e) => onPatchOAuth({ clientAssertionAlgorithm: e.target.value })}
                disabled={readOnly}
                aria-describedby={fieldId("assertion-algorithm-hint")}
              >
                {CLIENT_ASSERTION_ALGORITHMS.map((algorithm) => (
                  <option key={algorithm} value={algorithm}>
                    {algorithm === "RS256"
                      ? t("connections.assertionAlgRs256", "RS256 — PKCS#1 v1.5 (default)")
                      : t("connections.assertionAlgPs256", "PS256 — RSASSA-PSS")}
                  </option>
                ))}
              </select>
              <p id={fieldId("assertion-algorithm-hint")} className="text-xs text-muted-foreground">
                {t(
                  "connections.clientAssertionAlgorithmHint",
                  "How the client assertion is signed. Both use the same RSA key. Choose PS256 if the identity provider requires it.",
                )}
              </p>
            </div>
          </div>
        )}
    </div>
  );
}

/* ─── Where the credential comes from ───────────────────────────── */

const BINDING_ICONS: Record<Binding, LucideIcon> = {
  SERVICE: KeyRound,
  CALLER_SUPPLIED: UserRoundKey,
  PER_USER: UserRound,
  MAILBOX: Mailbox,
};

/**
 * The binding decision an author makes, for the two auth types that have one.
 *
 * STATIC: `SERVICE` or `CALLER_SUPPLIED`. The choice is about authority, not
 * convenience: an agent holding one shared key can reach everything that key
 * can, and only its own reasoning stands between a user and data they should
 * not see. A caller-supplied credential makes the target platform's
 * permissions the boundary instead.
 *
 * OAUTH2_AUTHORIZATION_CODE: `PER_USER` (each person links their own account)
 * or `MAILBOX` (an administrator links dedicated mailboxes for the email
 * channel). Every other type has exactly one binding and the editor sets it
 * silently.
 *
 * A real radio group, like the auth-type chooser it sits beside.
 */
function BindingChooser({
  authType,
  value,
  onChange,
  readOnly,
  error,
  idPrefix,
  labelClass,
}: {
  authType: "STATIC" | "OAUTH2_AUTHORIZATION_CODE";
  value: Binding;
  onChange?: (binding: Binding) => void;
  readOnly?: boolean;
  error?: ConnectionErrors["binding"];
  idPrefix: string;
  labelClass: string;
}) {
  const { t } = useTranslation();
  const groupRef = useRef<HTMLDivElement>(null);
  const options = legalBindings(authType);
  const legend =
    authType === "STATIC"
      ? t("connections.bindingChooser", "Where the key comes from")
      : t("connections.bindingChooserOAuth", "Whose account is linked");
  const disabled = readOnly || !onChange;

  const move = (delta: number) => {
    if (disabled) return;
    const index = options.indexOf(value);
    const next = options[(index + delta + options.length) % options.length]!;
    groupRef.current
      ?.querySelector<HTMLElement>(`[data-testid="${idPrefix}-binding-choice-${next}"]`)
      ?.focus();
    onChange(next);
  };

  return (
    <fieldset className="space-y-1.5">
      <legend className={labelClass}>{legend}</legend>
      <div
        ref={groupRef}
        role="radiogroup"
        aria-label={legend}
        aria-invalid={error !== undefined || undefined}
        className="grid gap-2 sm:grid-cols-2"
        onKeyDown={(e) => {
          if (e.key === "ArrowDown" || e.key === "ArrowRight") {
            e.preventDefault();
            move(1);
          } else if (e.key === "ArrowUp" || e.key === "ArrowLeft") {
            e.preventDefault();
            move(-1);
          }
        }}
      >
        {options.map((binding) => {
          const Icon = BINDING_ICONS[binding];
          const selected = value === binding;
          return (
            <button
              key={binding}
              type="button"
              role="radio"
              aria-checked={selected}
              tabIndex={selected ? 0 : -1}
              disabled={disabled}
              onClick={() => onChange?.(binding)}
              data-testid={`${idPrefix}-binding-choice-${binding}`}
              className={`flex items-start gap-2.5 rounded-lg border p-3 text-start transition-colors disabled:cursor-default ${
                selected
                  ? "border-primary bg-primary/5"
                  : "border-border hover:border-primary/40 hover:bg-secondary/50"
              }`}
            >
              <Icon
                className={`mt-0.5 h-4 w-4 shrink-0 ${selected ? "text-primary" : "text-muted-foreground"}`}
                aria-hidden="true"
              />
              <span className="min-w-0">
                <span className="block text-xs font-medium text-foreground">
                  {bindingLabel(t, binding)}
                </span>
                <span className="block text-[11px] text-muted-foreground">
                  {bindingChoiceBody(t, binding)}
                </span>
              </span>
            </button>
          );
        })}
      </div>
      <ValidationMessage code={error} testId={`${idPrefix}-binding-error`} />
    </fieldset>
  );
}

function bindingChoiceBody(t: ReturnType<typeof useTranslation>["t"], binding: Binding): string {
  switch (binding) {
    case "CALLER_SUPPLIED":
      return t(
        "connections.bindingChoice.callerSuppliedBody",
        "{{productName}} stores nothing. The system calling {{productName}} sends each user's own credential with every request, so the agent can do only what that user can do — the target's own permissions are the boundary.",
      );
    case "SERVICE":
      return t(
        "connections.bindingChoice.serviceBody",
        "One key in the vault, sent for everyone. Simple — but the agent can reach everything that key can.",
      );
    case "PER_USER":
      return t(
        "connections.bindingChoice.perUserBody",
        "Each person connects their own account and the agent acts as them.",
      );
    case "MAILBOX":
      return t(
        "connections.bindingChoice.mailboxBody",
        "An administrator links dedicated mailboxes (Google Workspace) for email integrations. Usable only for reading and answering that mailbox's mail — never by tools.",
      );
  }
}

/* ─── What the caller has to send ───────────────────────────────── */

/**
 * The exact header an integrator attaches, in place of the value field a
 * shared key would have.
 *
 * Shown rather than described: the format — connection name, one space, then
 * the whole header value — is the one thing the person wiring the calling
 * system needs to copy, and a sentence about it is easier to get subtly wrong
 * than the line itself.
 */
function CallerSuppliedNotice({
  name,
  headerName,
  testId,
}: {
  name: string;
  headerName: string;
  testId: string;
}) {
  const { t } = useTranslation();
  const connectionName = name.trim() || "<name>";
  return (
    <div
      className="space-y-2 rounded-lg border border-border bg-muted/30 p-3 text-xs"
      data-testid={testId}
    >
      <p className="font-medium text-foreground">
        {t("connections.callerSuppliedHeaderTitle", "What the calling system sends")}
      </p>
      <code
        className="block overflow-x-auto rounded bg-muted/60 px-2 py-1.5 font-mono text-[11px] text-foreground"
        dir="ltr"
      >
        {CALLER_CREDENTIAL_HEADER}: {connectionName} {"<value>"}
      </code>
      <p className="text-muted-foreground">
        {t("connections.callerSuppliedHeaderBody", {
          header: headerName.trim() || "Authorization",
          defaultValue:
            "One header per request: the connection name, a space, then the whole value to send as {{header}} — scheme included, so “Bearer abc” needs no escaping. The credential lives for that request only and is never stored.",
        })}
      </p>
      <p className="text-muted-foreground">
        {t(
          "connections.callerSuppliedNeedsAuth",
          "The caller must be signed in to {{productName}}. A request without the credential fails rather than going out unauthenticated — including when a paused tool call is resumed — and this connection is withheld from MCP and A2A discovery.",
        )}
      </p>
    </div>
  );
}
