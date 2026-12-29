import { api, ApiError, server } from "./api";
import { sealedSize } from "./crypto";
import { openTab } from "./platform";
import { store } from "./store.svelte";
import type { PlanName } from "./types";
import { ui } from "./ui.svelte";

export interface Account {
  email: string;
  plan: PlanName;
  used: number;
  space: number;
  /** What happens to a file that doesn't fit. */
  full: "ask" | "always";
  /** Paid until then. */
  until: number | null;
  renews: boolean;
  /** Paid by the year, when it could be by the month too. */
  yearly?: boolean;
  paid: boolean;
  /** The plan has ended and there is more than fits. The oldest files will be deleted then. */
  grace: number | null;
}
export const getAccount = () => api<Account>("GET", "/api/account");
export const setFull = (full: Account["full"]) => api("PATCH", "/api/account", { full });

/** Everything people read about the plans comes from here, so prices and texts change without a new version of the apps. */
export interface Plans {
  plans: { id: PlanName; name: string; price: string; space: string; note: string; button: string; year?: { price: string; button: string } }[];
  rows: { name: string; values: string[] }[];
  notes: { title: string; text: string }[];
  small: string;
  links: string;
  /** Why to have one for a live location of 8 hours. */
  live?: string;
  /** Why to have one for a link that can change a checklist. */
  lists?: string;
  /** Shown instead of the buttons while plans can't be bought. */
  soon?: string;
}
let plans: Promise<Plans> | undefined;
export const getPlans = () =>
  (plans ??= fetch(`${server.url}/plans.json`, { signal: AbortSignal.timeout(15_000) })
    .then((r) => (r.ok ? r.json() : Promise.reject(new ApiError(r.status, "The plans can't be loaded."))))
    .catch((e) => ((plans = undefined), Promise.reject(e))));
/** None after the biggest one, or after one that isn't in the list. */
export const nextPlan = (p: Plans, plan: PlanName) => p.plans.find((_, i) => p.plans[i - 1]?.id === plan);

type Page = { url?: string; confirm?: { text: string; yes: string } };
/** True when the plan has changed at once, false when there is a page to pay on, null when they changed their mind. */
export async function buy(plan: PlanName, yearly?: boolean) {
  let { confirm }: Page = {};
  const changed = await openTab(async () => {
    const page = await api<Page>("POST", "/api/checkout", { plan, yearly });
    confirm = page.confirm;
    return page.url;
  });
  if (!confirm) return changed;
  // The saved card pays, so this is the only place where they see how much.
  if (!(await ui.ask(confirm.text, confirm.yes, false))) return null;
  await api("POST", "/api/checkout", { plan, yearly, agreed: true });
  return true;
}
export const manage = () => openTab(async () => (await api<Page>("POST", "/api/portal")).url);

export interface Space {
  files: number;
  bytes: number;
  from: number;
  to: number;
}
export const oldestFiles = (need: number) => api<Space>("GET", `/api/space?need=${need}`);
/** Only what the person has seen and agreed to, otherwise the server refuses it. */
export const makeSpace = (need: number, { files, bytes }: Space) => api("POST", "/api/space", { need, files, bytes });

/** The files that are waiting for space, from the one in each note that didn't fit. */
export const waitingFiles = () =>
  store.outbox.flatMap((o) => {
    if (!o.need) return [];
    const at = o.files.findIndex((f) => sealedSize(f.size) === o.need);
    return o.files.slice(Math.max(0, at));
  });
