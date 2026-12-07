# Contributing to Rose & Roots

Use Git, a Java 21 JDK, and the checked-in Gradle wrapper. Connected verification uses Windows, trusted HTTPS, and disposable PostgreSQL 17. [Development and verification](docs/development.md)

~~~powershell
git clone https://github.com/Fiyametarose/rose-roots-restaurant.git
cd rose-roots-restaurant
git switch main
git pull --ff-only
git switch -c your-topic-branch
.\gradlew.bat build
~~~

## Submit a reviewable change

1. Keep each pull request focused. Describe the behavior, affected modules, test commands, and checks that remain open.
2. Coordinate shared API changes and migrations with reviewers of the Customer, staff, and backend modules. Keep accepted order snapshots and migration history compatible.
3. Run the affected tests. Use disposable records and separate named profiles for connected checks. Report PostgreSQL skips, fixture-based payment checks, and physical Windows checks accurately.
4. Open the pull request against `main`. Reviewers should check behavior, authorization, migrations, launchers, and whether the reported evidence supports the change.

Keep credentials, recovery codes, private keys, database dumps, local profiles, and build outputs out of commits. Use the authorized maintenance procedure for the persistent restaurant installation. [Windows deployment guide](docs/showcase-windows.md)

Author attribution follows the [repository history](https://github.com/Fiyametarose/rose-roots-restaurant/commits/main/) and [contributors graph](https://github.com/Fiyametarose/rose-roots-restaurant/graphs/contributors). Preserve existing attribution when moving or revising project material.
