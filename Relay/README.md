# Pocket relay

This optional personal deployment lets a paired phone and Mac exchange items without sharing a network. Local transfer works without Azure. The Sift desktop client is distributed separately.

## Deployment

Use an existing Azure Storage account and a Linux VM with systemd, Python 3, venv and outbound HTTPS. The VM needs a managed identity with Storage Blob Data Contributor and permission to issue user delegation keys for this account. The provisioning login needs to create private containers and request scoped service SASs. Use a dedicated account or restrict other workloads that can access this identity. No inbound listener or public VM IP is required. VM, storage, requests, transfer and any provider retention still count towards normal usage.

Run these commands from the repository root on the owner Mac with Azure CLI signed in to the same subscription as the VM.

```sh
python3 -B -m unittest discover -v -s Relay -p 'test_*.py'
python3 Relay/provision.py STORAGE_ACCOUNT
python3 Relay/deploy.py --group RESOURCE_GROUP --vm VM_NAME
```

Provisioning creates a random prefix for the private control, lease and update containers. It installs local configuration under ~/.local/share/pocket-tools and the Sift application support directory. Treat these files, QR codes, release builds with private feeds, and signing material as private. Renew read access and distribute updated builds before expiry. Local builds without update keys can point POCKET_RELEASE_HOME at an empty directory.

The broker grants a one-time invitation, then refreshes access to one mailbox. The clients authenticate media, previews, requests and search records with keys held by the paired devices. The VM can see transfer timing and sizes. The working limit is 2 GiB or 8,192 objects per mailbox. Unacknowledged data expires after 14 days, acknowledgements after 30. Azure soft-delete retention may keep recoverable objects longer. Disconnect on the Mac to revoke a pair. Neither deleting a source nor disconnecting deletes completed copies on the other device.

## Sorting and search

The optional sorter receives a separate, readable request with a small number of masked text fragments, broad labels and random item tokens. Masking is best effort. Disable smart sorting when even a short text hint should stay on the device. The sorter has no need for media, paths or the complete OCR index. It uses rules first. For ambiguous entries it can use Claude Code with a separately authorised subscription under the isolated pocket-sort user. No provider sign-in or API key is shipped in this repository. An absent login, unavailable model or exhausted budget leaves rules and local search available.

The automatic model budget is four calls per UTC day, including failures, with up to 12 items per batch. Cache entries use a digest and the classification for 90 days. Ordinary searches do not invoke the model. Explicit questions in Sift use the chosen assistant on the Mac independently.

## Verification

The offline tests use temporary databases, a simulated mailbox and a fake classifier. They cover invitation scope, expiry, disconnection, replay, malformed data, sensitive inputs, cache reuse and usage limits. They do not require storage, an Azure login, or a model subscription. Live pairing requires a provisioned owner and a phone. Never post logs containing signed URLs or pairing codes.
