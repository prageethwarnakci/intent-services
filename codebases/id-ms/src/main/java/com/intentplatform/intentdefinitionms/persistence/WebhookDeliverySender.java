package com.intentplatform.intentdefinitionms.persistence;

public interface WebhookDeliverySender {

  WebhookDeliveryResult send(String callbackUrl, String payloadBody);
}
