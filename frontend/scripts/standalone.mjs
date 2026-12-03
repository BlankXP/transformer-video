import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const mode = process.argv[2];
if (mode !== "start" && mode !== "package") {
  throw new Error("Expected start or package");
}

function run(command, args, options) {
  const result = spawnSync(command, args, { stdio: "inherit", ...options });
  if (result.error) throw result.error;
  if (result.signal) process.kill(process.pid, result.signal);
  if (result.status !== 0) process.exit(result.status ?? 1);
}

run(process.execPath, [process.env.npm_execpath, "run", "build"], {
  cwd: fileURLToPath(new URL("../", import.meta.url)),
});

// cmd.exe 只接收下方固定的 Maven 参数，用于执行 Windows 的 mvn.cmd。
const cwd = fileURLToPath(new URL("../../backend/", import.meta.url));
const mavenArgs = ["-Dfrontend.dist=../frontend/dist", "clean", mode === "package" ? "package" : "spring-boot:run"];
if (process.platform === "win32") {
  run(["mvn.cmd", ...mavenArgs].join(" "), [], { cwd, shell: true });
} else {
  run("mvn", mavenArgs, { cwd });
}
