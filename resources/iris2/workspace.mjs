import {execFileSync} from "node:child_process";
import {fileURLToPath} from "node:url";
const file = path => fileURLToPath(new URL(path, import.meta.url));
export function workspace(request) {
  return JSON.parse(execFileSync("python3", ["-I", file("./workspace.py"), file("../")],
                               {input:JSON.stringify(request),timeout:20000,encoding:"utf8"}));
}
