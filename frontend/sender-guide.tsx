import { api } from './api';
import { CatalogStatus, Feedback, useAction, useCatalog } from './control';
import type { Draft } from './models';

type Guide = {
  version: number; body: string; recipient: string | null; canNotify: boolean; test: boolean;
  attachesCertificate: boolean; status: string;
};

export function SenderInstructions({ draft }: { draft: Draft }) {
  const path = `drafts/${draft.id}/sender-guide`;
  const guide = useCatalog<Guide>(path, false, true, draft);
  const action = useAction(guide.reload);
  const content = guide.data?.version === draft.activeVersion ? guide.data : null;
  if (!content) return <CatalogStatus error={guide.error} loading={!guide.error} empty={false} />;

  return <div className="sender-instructions">
    {content.status && <p className={content.canNotify ? 'muted' : 'alert'}>{content.status}</p>}
    {content.recipient && <p>{content.test ? 'Test recipient' : 'Sender contact'} <strong>{content.recipient}</strong></p>}
    <textarea aria-label="Sender email preview" readOnly rows={8} value={content.body} />
    {content.attachesCertificate && <p className="muted">Attachment <code>intellitransfer-public-key.asc</code></p>}
    <button type="button" disabled={!content.canNotify || action.busy} onClick={() => void action.run(
      () => api(`${path}/notify`, { version: content.version, recipient: content.recipient }),
      content.test ? 'Test email submitted.' : 'Sender email submitted to the mail relay.',
    )}>{content.test ? 'Send test email' : 'Notify sender'}</button>
    <Feedback status={action.status} />
  </div>;
}
