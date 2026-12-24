## fix(email): follow-ups to send-out, pause narration and the origin taint (2026-12-24)

**Repo:** EDDI (`fix/email-sendout-followups`)

### A mail that runs twice no longer sends an internal mail twice (#1758)

A crash between an internal send that needs no approval and the storing of its turn made the sweeper submit the
inbound mail again. The model could then issue a new tool-call id, which the ledger did not recognise, and the same
person got a second mail.

Each submission of a mail is now one *run*, named in the turn's send-out grant and in the ledger row's `sourceRef`. A
send to a recipient that another run of the same mail already mailed needs approval, whatever `approveInternal` says,
and the preview says "Possible repeat". The check is repeated after the row is reserved, so two runs at the same time
cannot both send directly. It is not keyed on the text, because a second run may word the mail differently. Several
mails to one recipient within one run stay possible.
