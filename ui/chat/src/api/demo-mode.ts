/**
 * Whether the route is EDDI's showcase, `/chat/demo/showcase`. Apart from the
 * script itself (demo-api.ts), which only that route loads.
 */
export function isDemoMode(environment?: string, agentId?: string): boolean {
  return environment === "demo" && agentId === "showcase";
}
