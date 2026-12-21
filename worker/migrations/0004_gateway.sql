-- Instruments as their own devices behind a gateway (docs/DEVICE_MODEL.md section 2): a phone (the
-- benchlink app) or a PC agent adds the instruments it reaches with its own key
-- (POST /device/connect/instrument); they keep its id as their gateway.

ALTER TABLE devices ADD COLUMN gateway_id TEXT;
CREATE INDEX devices_gateway ON devices (gateway_id);
