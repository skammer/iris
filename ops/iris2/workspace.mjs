import {execFileSync} from "node:child_process";
import {homedir} from "node:os";
import {fileURLToPath} from "node:url";
export function workspace(request) {
  const jar = process.env.IRIS_JAR || homedir()+"/.local/bin/iris.jar";
  const root = fileURLToPath(new URL("../", import.meta.url));
  return JSON.parse(execFileSync("java", ["-cp", jar, "clojure.main", "-m", "agent.workspace.local", root],
                               {input:JSON.stringify(request),timeout:30000,encoding:"utf8"}));
}
