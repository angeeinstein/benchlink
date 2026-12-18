// Where the dashboard returns after login: the app page that was asked for, so a bookmarked device
// or bench page survives a sign-in. Only paths inside the app are accepted (never another site).

export function safeNext(next: string | null | undefined): string | null {
  if (!next || next.length > 500) return null;
  if (!/^\/app\/[A-Za-z0-9\-._~%/?=&+]*$/.test(next)) return null;
  if (next.includes("//") || next.includes("\\") || /%2f|%5c/i.test(next)) return null;
  return next;
}
