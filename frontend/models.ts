import type { Schema } from './schema';

export type Participant = {
  id: string;
  name: string;
  owner: string;
  type: 'External' | 'Internal';
  ownerSubject?: string;
  intakeSubject?: string;
  contactEmail?: string;
};

export type TransferDirection = 'INBOUND' | 'OUTBOUND';

export const transferDirections = {
  INBOUND: { label: 'Inbound', from: 'External', to: 'Internal' },
  OUTBOUND: { label: 'Outbound', from: 'Internal', to: 'External' },
} as const;

export type Draft = {
  id: string;
  name: string;
  participantId: string;
  destinations: string[];
  destinationEndpointIds: string[];
  fields: string[];
  status: string;
  version: number;
  candidateSchema?: Schema;
  activeVersion?: number | null;
  direction?: TransferDirection | null;
};

export type Endpoint = {
  id: string; participantId: string; name: string; protocol: string; type: Participant['type'];
  participantName?: string; address: string; testAddress: string;
};

export function endpointLabel(endpoint: Endpoint) {
  return [endpoint.name, endpoint.participantName, endpoint.protocol].filter(Boolean).join(' · ');
}

export function routeDirection(source: Participant['type'] | undefined, destination: Participant['type']) {
  return source ? `${source} → ${destination}` : `${destination} destination`;
}
export type Key = { id: string; participantId: string; name: string; purpose: 'INBOUND' | 'OUTBOUND' | 'SIGN' | 'VERIFY';
  fingerprint: string; expiresAt: string; state: string };
export type Route = {
  endpointId: string; encryptionKey: string | null; signingKey: string | null;
  approvedBy?: string | null; filenamePattern?: string | null;
};
export type Contract = {
  registrationId: string;
  version: number;
  schema: Schema;
  businessPurpose: string;
  retentionDays: number;
  sourceEndpoint: string | null;
  sourceName: string | null;
  intervalMinutes: number | null;
  inboundKey: string | null;
  senderKey: string | null;
  denySensitive: boolean;
  routes: Route[];
  publishedAt: string | null;
};
