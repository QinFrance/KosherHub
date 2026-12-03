import { bindings, defineConfig, triggers } from "cf/config";

export default defineConfig({
  worker: {
    name: "jhub-dl-proxy",
    compatibilityDate: "2026-12-01",
    entrypoint: "src/index.js",
    triggers: [
      triggers.fetch({
        pattern: "hub.jtechforums.org/dl*",
        zone: "jtechforums.org",
      }),
    ],
    env: {
      MANIFEST_URL: bindings.text(
        "https://raw.githubusercontent.com/QinFrance/KosherHub/main/frontend/src/jsMain/resources/dl-manifest.json"
      ),
      MANIFEST_TTL_SECONDS: bindings.text("120"),
    },
  },
});
