# Security Policy

## Supported versions

The app is in beta and ships from the latest release on
[GitHub Releases](https://github.com/BRF-Tech/filex-mobile/releases). A fix for
a hole that can be exploited in a released version ships as a new release of
its own. Please keep the app up to date (Obtainium does that for you).

## Reporting a vulnerability

**Please do not open a public issue for security problems.**

Report privately instead: use this repository's **private vulnerability
reporting** (the **Security** tab → **Report a vulnerability**). This opens a
channel visible only to the maintainers. Alternatively, email
**security@brf.sh**.

Include, where possible:

- the app version (Settings → Apps → filex) and the filex server version,
- the phone and its Android version,
- a description and the impact,
- steps to reproduce or a proof of concept,
- any suggested fix.

We aim to acknowledge a report within a few days and to ship a fix or a
mitigation as soon as practical, agreeing a disclosure timeline with you.

## Scope

This repository covers the app: the shell, its native Android (and iOS) code
and how it stores and uses an account's key. A problem in the file view itself
or in the server belongs to [filex](https://github.com/BRF-Tech/filex); report
it there the same way. If you are not sure, report it here and we will move it.
