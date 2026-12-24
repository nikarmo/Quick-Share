export interface AppVersionInfo {
  version: string;
  buildNumber: string;
  buildDate: string;
  isReleaseTag: boolean;
  label: string;
}

const version = typeof APP_VERSION === 'string' && APP_VERSION ? APP_VERSION : '1.0.0';
const buildNumber = typeof APP_BUILD === 'string' && APP_BUILD ? APP_BUILD : 'dev';
const buildDate =
  typeof APP_BUILD_DATE === 'string' && APP_BUILD_DATE ? APP_BUILD_DATE : new Date().toISOString();
const isReleaseTag = typeof APP_IS_RELEASE_TAG === 'boolean' ? APP_IS_RELEASE_TAG : false;

const label = isReleaseTag
  ? `v${version}`
  : buildNumber === 'dev'
    ? `v${version}+dev`
    : `v${version}+b${buildNumber}`;

export const APP_VERSION_INFO: AppVersionInfo = {
  version,
  buildNumber,
  buildDate,
  isReleaseTag,
  label,
};
