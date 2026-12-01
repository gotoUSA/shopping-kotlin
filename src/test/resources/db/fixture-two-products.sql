-- Rows shaped the way the Django application writes them.
-- Django model defaults live in Python, not in the database, so every NOT NULL column
-- must be given explicitly here (and by any Kotlin code that inserts into these tables).

INSERT INTO shopping_users (id, password, is_superuser, username, first_name, last_name, email,
    is_staff, is_active, date_joined, phone_number, postal_code, address, address_detail,
    is_email_verified, is_phone_verified, agree_marketing_email, agree_marketing_sms,
    membership_level, points, is_withdrawn, is_seller)
VALUES (1, '!', false, 'buyer1', '', '', 'buyer1@example.com',
    false, true, '2026-12-01 09:00:00+09', '', '', '', '',
    true, false, false, false,
    'bronze', 0, false, false);

INSERT INTO shopping_category (id, name, slug, description, created_at, updated_at, is_active,
    lft, rght, tree_id, level)
VALUES (1, 'test', 'test', '', now(), now(), true, 1, 2, 1, 0);

INSERT INTO shopping_product (id, name, slug, description, short_description, price, stock,
    is_available, sku, brand, tags, view_count, sold_count, created_at, updated_at, is_active,
    category_id)
VALUES
    (10, 'Product A', 'product-a', '', '', 10000, 20, true, 'SKU-A', '', '', 0, 0, now(), now(), true, 1),
    (20, 'Product B', 'product-b', '', '', 25000, 20, true, 'SKU-B', '', '', 0, 0, now(), now(), true, 1);

INSERT INTO shopping_carts (id, is_active, created_at, updated_at, user_id)
VALUES (1, true, now(), now(), 1);

-- Product 10 added first, product 20 added later: Django's default ordering (-added_at)
-- returns 20 then 10, the opposite of the lock order.
INSERT INTO shopping_cart_items (id, quantity, added_at, updated_at, cart_id, product_id, price_at_add)
VALUES
    (1, 1, '2026-12-01 10:00:00+09', '2026-12-01 10:00:00+09', 1, 10, 10000),
    (2, 2, '2026-12-01 10:05:00+09', '2026-12-01 10:05:00+09', 1, 20, 25000);
