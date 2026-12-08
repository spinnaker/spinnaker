import codeCoverageTask from '@cypress/code-coverage/task';
import { defineConfig } from 'cypress';

module.exports = defineConfig({
  e2e: {
    baseUrl: 'http://localhost:5173',
    specPattern: 'cypress/integration/**/*.spec.{js,jsx,ts,tsx}',
    supportFile: 'cypress/support/index.js',
    scrollBehavior: 'center',
    experimentalStudio: true,
    defaultCommandTimeout: 5000, // 5 seconds
    setupNodeEvents(on, config) {
      // headless browsers default to a 1280x720 window, which crops and scales screenshots of a wide layout
      on('before:browser:launch', (browser, launchOptions) => {
        if (process.env.CYPRESS_WINDOW_SIZE) {
          const size = process.env.CYPRESS_WINDOW_SIZE.replace('x', ',');
          if (browser.family === 'chromium') {
            launchOptions.args.push(`--window-size=${size}`, '--force-device-scale-factor=1');
          }
        }
        return launchOptions;
      });
      codeCoverageTask(on, config);
      return config;
    },
  },
});
