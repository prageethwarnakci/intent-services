alter table webhook_delivery_outbox add column claim_expires_at timestamp;

create index idx_webhook_delivery_outbox_claim_expires on webhook_delivery_outbox (claim_expires_at);
