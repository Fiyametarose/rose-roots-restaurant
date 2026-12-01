# Showcase menu photographs

The 20 JPEGs in `scripts/showcase-photos/` are illustrative restaurant assets. Lentil Sambusa reuses the original generated photograph from the Customer project. The remaining images are original generated food photography prepared for the named showcase recipes. See the [earlier Customer asset record](customer-interface-plan.md) for the reused image provenance.

On the Server PC, run the read-only plan first if you want to inspect the existing dish IDs and pending uploads independently. The apply command also completes the entire dry-run plan before uploading. Both commands verify the local showcase HTTPS listener and its PostgreSQL 17 connection on port 55434, and use the existing Manager sign-in.

```powershell
.\scripts\update-showcase-photos.ps1
.\scripts\update-showcase-photos.ps1 -Apply
```

Enter the showcase Manager password at the masked prompt. The tool keeps valid images already attached, uploads missing ones, and uses each dish's current edit version to preserve concurrent Manager changes. It verifies the existing dish IDs and business fields, then decodes each published JPEG. Uploads use the backend's configured persistent menu-image directory.

The connected Customer menu reads published images from the backend. An open menu refreshes approximately every 15 seconds. Reopening the menu also fetches the current catalog. The Kitchen PC needs no client change.
