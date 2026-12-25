#!/usr/bin/env node
// Prints the versionCode currently live on Google Play's production track.
// Read-only: opens a throwaway edit, reads the track, deletes the edit.
//
//   PLAY_CREDENTIALS=/path/to/service-account.json node scripts/play-production-version.js
//
// No dependencies -- Node's crypto signs the service-account JWT directly.
const crypto = require('crypto');
const fs = require('fs');

const PACKAGE = 'com.radiopit';
const API = 'https://androidpublisher.googleapis.com/androidpublisher/v3/applications';

const b64url = (v) => Buffer.from(v).toString('base64url');

async function accessToken(creds) {
  const now = Math.floor(Date.now() / 1000);
  const claims = {
    iss: creds.client_email,
    scope: 'https://www.googleapis.com/auth/androidpublisher',
    aud: 'https://oauth2.googleapis.com/token',
    iat: now,
    exp: now + 600,
  };
  const unsigned = `${b64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }))}.${b64url(JSON.stringify(claims))}`;
  const signature = crypto.sign('RSA-SHA256', Buffer.from(unsigned), creds.private_key).toString('base64url');
  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: `${unsigned}.${signature}`,
    }),
  });
  if (!res.ok) throw new Error(`token request failed: ${res.status} ${await res.text()}`);
  return (await res.json()).access_token;
}

// `releases` is the production track's release list as the API returns it:
//   [{ name, status, versionCodes: ['25'], ... }, ...]
// Return the single versionCode (a number) that users are on right now, or
// null if nothing has ever been released to production.
function liveVersionCode(releases) {
  // Highest fully rolled-out code: during a staged rollout everyone has at
  // least that version. Drafts and halted releases are not live.
  const codes = releases
    .filter((r) => r.status === 'completed')
    .flatMap((r) => (r.versionCodes || []).map(Number));
  return codes.length ? Math.max(...codes) : null;
}

async function main() {
  const path = process.env.PLAY_CREDENTIALS;
  if (!path) throw new Error('PLAY_CREDENTIALS is not set (path to the service-account JSON)');
  const token = await accessToken(JSON.parse(fs.readFileSync(path, 'utf8')));
  const headers = { Authorization: `Bearer ${token}` };

  const edit = await fetch(`${API}/${PACKAGE}/edits`, { method: 'POST', headers });
  if (!edit.ok) throw new Error(`could not open edit: ${edit.status} ${await edit.text()}`);
  const { id } = await edit.json();

  try {
    const res = await fetch(`${API}/${PACKAGE}/edits/${id}/tracks/production`, { headers });
    if (res.status === 404) return console.log('none');
    if (!res.ok) throw new Error(`could not read production track: ${res.status} ${await res.text()}`);
    const { releases = [] } = await res.json();
    console.log(liveVersionCode(releases) ?? 'none');
  } finally {
    // Never leave the edit open -- it would hold a lock on the app's draft state.
    await fetch(`${API}/${PACKAGE}/edits/${id}`, { method: 'DELETE', headers });
  }
}

main().catch((e) => {
  console.error(e.message);
  process.exit(1);
});
