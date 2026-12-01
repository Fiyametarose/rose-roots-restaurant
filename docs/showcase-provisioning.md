# Provision the dedicated Windows showcase

Run from the repository root on the Server PC. The script requires the dedicated Docker Desktop PostgreSQL 17 container `rose-roots-showcase-db`, bound to loopback port 55434, and the local trusted V26 backend at `https://rose-server.demo.test:8443`. The hostname must resolve to the Server PC and the certificate must be trusted by Windows PowerShell. The script checks the database and backend connection before applying changes.

```powershell
.\scripts\initialize-showcase.ps1
.\scripts\initialize-showcase.ps1 -Apply
```

First review the dry-run plan. The apply command shows the plan again and asks you to type **PROVISION SHOWCASE** before making any restaurant data changes. Enter the existing bootstrap Manager password at the masked prompt. For missing staff accounts, enter the six temporary passwords from the agreed local scheme in this order when prompted: `chef1`, `chef2`, `chef3`, `waiter1`, `waiter2`, `supervisor1`. Skip an account's password when the script reuses that account. Keep credentials out of transcripts and source control.

The plan seeds 20 dishes with KES pricing and named preparation stations. Optional extras carry separate allergen and workload details. Food and allergen entries describe the fixture recipes. Check ingredients against the products actually used before serving them. The plan prepares Tables 01 through 05, adds Chef assignments at Hot Kitchen, Cold Preparation and Beverages, and assigns Waiter 1 to 01 through 03 and Waiter 2 to 04 and 05 while retaining existing assignments. Staff start their own shifts. An existing inactive or incompatible staff account or a conflicting catalog record requires Manager review. If an API request fails, previously successful operations are preserved. Review the cause and repeat the dry run before applying again.

Use [the showcase launcher guide](showcase-windows.md#first-time-setup) to connect the clients. In Manager, reuse a valid installed Kitchen workstation credential and Customer terminal credential when available. Check the terminal's assigned table. If one is missing, use the Manager provisioning workflow and the masked installer to store its credential. Choose a dedicated showcase profile on each PC and launch Kitchen through that profile. The installed launcher selects connected mode and sets its origin, trust configuration and workstation credential. Personal staff sign-in happens separately inside Kitchen. Avoid using the original restaurant's profiles for the showcase.

After provisioning, the Manager should verify the menu and assignments. Sign in on Kitchen as a Chef, Waiter and Supervisor, start the relevant duty shifts, and use Customer to place a real test order for the demonstration. Run automated checks on disposable databases.

