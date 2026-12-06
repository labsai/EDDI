/**
 * Form-side rules of a `discord` channel integration. The backend re-checks
 * every one of them, and on save also asks Discord, with the connection's bot
 * token, which application the token belongs to (its id and public key must
 * match) and whether the channel is a text channel of an allowed server.
 */

const SNOWFLAKE = /^[1-9][0-9]{16,19}$/;
const PUBLIC_KEY = /^[0-9a-fA-F]{64}$/;
const COMMAND_NAME = /^[a-z0-9_-]{1,32}$/;

/** Whether a value is a Discord snowflake: a decimal 64-bit id, 17–20 digits. */
export function isDiscordSnowflake(value: string): boolean {
  return SNOWFLAKE.test(value);
}

/**
 * Whether a comma-separated list holds only snowflakes. An empty list is valid
 * unless `required`; one bad entry fails the whole list, as on the backend.
 */
export function isDiscordSnowflakeList(raw: string | undefined, required = false): boolean {
  const value = (raw ?? "").trim();
  if (!value) return !required;
  return value.split(",").every((v) => SNOWFLAKE.test(v.trim()));
}

/** The platformConfig keys the form checks before a save that are wrong. */
export function discordConfigProblems(platformConfig: Record<string, string>): string[] {
  const problems: string[] = [];
  if (!SNOWFLAKE.test(platformConfig.applicationId ?? "")) problems.push("applicationId");
  if (!PUBLIC_KEY.test(platformConfig.publicKey ?? "")) problems.push("publicKey");
  if (!(platformConfig.connection ?? "").trim()) problems.push("connection");
  if (!isDiscordSnowflakeList(platformConfig.allowedGuildIds, true)) problems.push("allowedGuildIds");
  if (!SNOWFLAKE.test(platformConfig.channelId ?? "")) problems.push("channelId");
  const command = platformConfig.commandName ?? "";
  if (command && !COMMAND_NAME.test(command)) problems.push("commandName");
  if (!isDiscordSnowflakeList(platformConfig.hitlApproverUserIds)) problems.push("hitlApproverUserIds");
  return problems;
}

/**
 * The permissions the bot needs in its channel: View Channel, Send Messages,
 * Read Message History, Create Public Threads and Send Messages in Threads.
 * EDDI answers in a thread it starts, so the two thread bits are not optional.
 */
export const DISCORD_BOT_PERMISSIONS = (
  (1n << 10n) | (1n << 11n) | (1n << 16n) | (1n << 35n) | (1n << 38n)
).toString();

/**
 * The install link for a guild install with the `bot` and
 * `applications.commands` scopes and the permissions above.
 */
export function discordInstallUrl(applicationId: string): string {
  const params = new URLSearchParams({
    client_id: applicationId,
    scope: "bot applications.commands",
    permissions: DISCORD_BOT_PERMISSIONS,
    integration_type: "0",
  });
  return `https://discord.com/oauth2/authorize?${params.toString()}`;
}
