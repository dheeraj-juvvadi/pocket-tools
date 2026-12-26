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

All new inference in the worker uses `claude-sonnet-5-6`. Ready, visual indexing, assisted search and the text sorter reject results whose model usage is missing, mixed or unexpected. Existing descriptions and cached responses stay available. The legacy storage names for visual packets are unchanged so older clients can still read them.

The optional sorter receives a separate, readable request with a small number of masked text fragments, broad labels and random item tokens. Masking is best effort. Disable smart sorting when even a short text hint should stay on the device. This text-classification path uses no media, filesystem paths or complete OCR index. It uses rules first. For ambiguous entries it can use Claude Code with a separately authorised subscription under the isolated pocket-sort user. No provider sign-in or API key is shipped in this repository. An absent login, unavailable model or exhausted budget leaves rules and local search available.

The text sorter allows four model calls per UTC day, including failures, with up to 12 items per batch. Cached answers expire after 90 days and are scoped to a pairing, a capture type and a rules version. People requires visual evidence in a photo or video. Screenshots of players, posts and feeds can be grouped under Music, Media or Social even when cover art or avatars show faces. Ordinary searches do not invoke the model. Explicit questions in Sift use the chosen assistant on the Mac independently.

## Optional media archive, search and Ready

The preview broker stores content-addressed ciphertext on the VM’s existing disk. The preview and document pool has a 10 GB decimal ceiling, a 5 GiB free-space reserve and a separate bounded search index. Uploads require working space. Originals remain on their source device. The owner can provision a temporary staging share with `provision_stage.py` for large encrypted transfers.

A withdrawal clears the searchable record and its search terms. Spelling hints and visual descriptions shared by other live items remain available. The worker retains an opaque identifier and revision to prevent a late packet from restoring a removed item.

The search worker receives filenames, dates, media types and search terms under a separate key. It encrypts records, descriptions and vocabulary at rest. The worker is inside the trust boundary. If the owner enables visual analysis, selected low-resolution previews can be decrypted in memory for a numbered contact sheet. Sonnet 5.6 sees pixels and a captioning prompt. The CLI runs without file, shell or connector tools. Identical previews can reuse one description. Ordinary typing stays local. An explicit assisted search can use Sonnet when the index is inconclusive. It reuses cached answers and limits new requests to ten in 24 hours.

On Android, **Visual search** is a separate opt-in for the current pairing. It needs photo access, an active library link, smart Ready, an unmetered network, and a charging phone or at least 30% battery. Battery saver and excess heat pause the work. One encrypted request can be outstanding at a time. It contains up to 24 JPEG previews, each at most 288 pixels on its longest side and 16 KiB. The worker can process up to 24 phone batches in a rolling 24 hours, including retries. A video contributes one frame. The phone checks the job ID and each item's current revision before updating offline search. Acknowledged requests and replies are removed. Leftovers expire from the working queue after 48 hours. Switching the option off stops new sends and queues the pending batch for removal on the next connection. Existing search words are retained.

The optional Ready reader needs an authorised Claude Code installation and configured read-only connectors. It checks the enabled sources every five hours on the VM. A single durable schedule survives restarts, crosses midnight without a reset and catches up once after downtime. The first interval starts at the last check when upgrading. The encrypted result includes the next scheduled time for both devices. If the upload fails, the worker can retry a completed check after a restart without another model call. This temporary result is encrypted and discarded if the key, paired phone or selected sources change. Manual requests have a separate limit of five in 24 hours with an eight-minute cooldown. They never postpone a scheduled check. Within eight minutes of a scheduled pass, the next pass handles the request. It can read enabled message sources and check publicly visible Google Form fields. The worker validates source quotations, links, dates and file requirements before presenting suggestions. It cannot send mail, post messages, submit forms or select arbitrary local documents. Only files chosen for Ready are available to the paired device.

## Verification

The offline tests use temporary databases, a simulated mailbox and a fake classifier. They cover invitation scope, expiry, disconnection, replay, malformed data, sensitive inputs, cache reuse and usage limits. They do not require storage, an Azure login, or a model subscription. Live pairing requires a provisioned owner and a phone. Never post logs containing signed URLs or pairing codes.
