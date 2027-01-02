import type { BrowserGrant, DeskRights, Person, WebReads, WebWrites, WebShell, Empty } from './generated/web.js';
import type { state } from './state.js';
import type { desktopControls } from './desktop.js';

export type Input<T> = T extends Empty ? [data?: T] : [data: T];
export type Read = <K extends keyof WebReads>(op: K, ...data: Input<WebReads[K]['input']>) => Promise<WebReads[K]['output']>;
export type Write = <K extends keyof WebWrites>(op: K, ...data: Input<WebWrites[K]['input']>) => Promise<WebWrites[K]['output']>;
export type Shell = <K extends keyof WebShell>(op: K, ...data: Input<WebShell[K]['input']>) => Promise<WebShell[K]['output']>;
export interface DeskPort {
  grant: BrowserGrant;
  host: string;
  key: string;
  shell?: Shell;
  active(): boolean;
  read: Read;
  write: Write;
  logout(): Promise<void>;
}

export type DeskRoute =
  | { assistant: string; id?: number; room?: never }
  | { room: number; assistant?: never; id?: never };

export interface Common {
  previews: Map<string, string | undefined>;
  store: ReturnType<typeof state>;
  read: Read;
  write: Write;
  rights: DeskRights;
  host: string;
  save(): void;
  name(id?: string | null): string;
  room(id: number): string;
  error(e: unknown): void;
  go(route: DeskRoute): Promise<void>;
  roster(): void;
  refresh(): Promise<void>;
  hideList(): void;
  changeMode(mode: string, list?: boolean, load?: boolean): Promise<void>;
  title(): void;
  route(): DeskRoute | null;
  people(): Person[];
  problem(): string;
  mode(): string;
}

export type PreferencesPages = Record<string, [string, string, string, string, () => string]>;
export interface WithDesktop extends Common {
  native: ReturnType<typeof desktopControls> | null;
}
