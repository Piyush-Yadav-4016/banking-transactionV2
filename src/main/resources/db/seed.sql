INSERT INTO customer(customer_id, name, contact) VALUES
    ('C-DEMO-1', 'Demo Customer One', 'demo1@bank.local'),
    ('C-DEMO-2', 'Demo Customer Two', 'demo2@bank.local')
ON CONFLICT DO NOTHING;

INSERT INTO account(account_id, customer_id, balance, active) VALUES
    ('ACC-A', 'C-DEMO-1', 10000.00, true),
    ('ACC-B', 'C-DEMO-2', 2000.00, true),
    ('ACC-INACTIVE', 'C-DEMO-1', 500.00, false)
ON CONFLICT DO NOTHING;
