/** Transport-independent inputs of the single desktop. The browser transport
 * never exports a cookie, SSH key, or resident envelope to a view. */
interface DeskRights {
  assistants: string[];
  send: boolean;
  stop: boolean;
  groups: boolean;
  tasks: boolean;
  review: boolean;
  files: boolean;
  write: boolean;
}
interface BrowserGrant {
  id: string;
  label: string;
  expires: number;
  rights: DeskRights;
}
interface Directory {
  people: { id: string; name: string; last: number | null }[];
  rooms: { id: number; title: string; revision: number; members: string[] }[];
}
interface DeskPort {
  desktop?: boolean;
  shell?(op:string, data?:object): Promise<any>;
  home: string;
  grant: BrowserGrant;
  key: string;
  host: string;
  active(): boolean;
  read(op: 'directory'): Promise<Directory>;
  read(op: string, data?: object): Promise<any>;
  write(op: string, data?: object): Promise<any>;
  logout(): Promise<void>;
}
type DeskRoute =
  | { assistant: string; id?: number; room?: never }
  | { room: number; assistant?: never; id?: never };
