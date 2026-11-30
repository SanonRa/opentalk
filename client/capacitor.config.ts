import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'com.dorsetstudios.opentalk',
  appName: 'OpenTalk',
  webDir: 'dist',
  server: {
    androidScheme: 'https',
  },
  android: {
    path: '../platforms/android',
    allowMixedContent: true,
    backgroundColor: '#0f172a',
  },
};

export default config;
