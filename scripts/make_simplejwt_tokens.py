"""Writes the test tokens in src/test/resources/jwt/simplejwt-tokens.properties.

The tokens are made by djangorestframework-simplejwt itself, with the SIMPLE_JWT settings of the
Django project (HS256, claims token_type/exp/iat/jti/user_id), so the Kotlin tests check that Spring
accepts what Django really issues. Run it with a Python that has Django and simplejwt 5.5.1:

    python scripts/make_simplejwt_tokens.py > src/test/resources/jwt/simplejwt-tokens.properties

The key must match shop.jwt.signing-key in src/test/resources/config/application.properties.
"""
from datetime import timedelta

import django
from django.conf import settings

TEST_KEY = "test-only-django-secret-key-for-shopping-kotlin"
LONG = timedelta(days=36500)  # fixtures must not expire

settings.configure(
    SECRET_KEY=TEST_KEY,
    USE_TZ=True,
    INSTALLED_APPS=["django.contrib.contenttypes", "django.contrib.auth"],
    SIMPLE_JWT={
        "ALGORITHM": "HS256",
        "SIGNING_KEY": TEST_KEY,
        "ACCESS_TOKEN_LIFETIME": LONG,
        "REFRESH_TOKEN_LIFETIME": LONG,
        "USER_ID_FIELD": "id",
        "USER_ID_CLAIM": "user_id",
    },
)
django.setup()

import rest_framework_simplejwt  # noqa: E402
from rest_framework_simplejwt.tokens import AccessToken, RefreshToken  # noqa: E402
from rest_framework_simplejwt.backends import TokenBackend  # noqa: E402


class FakeUser:
    is_active = True

    def __init__(self, user_id):
        self.id = user_id


def access(user_id):
    return str(AccessToken.for_user(FakeUser(user_id)))


expired = AccessToken.for_user(FakeUser(1))
expired.set_exp(lifetime=timedelta(seconds=-60))

other_key = TokenBackend("HS256", signing_key="a-different-key-that-is-long-enough-for-hs256")
wrong_signature = other_key.encode(dict(AccessToken.for_user(FakeUser(1)).payload))

print(f"# simplejwt {rest_framework_simplejwt.__version__}, made by scripts/make_simplejwt_tokens.py")
print(f"access.user1={access(1)}")
print(f"access.user2={access(2)}")
print(f"access.staff3={access(3)}")
print(f"access.unverified4={access(4)}")
print(f"access.inactive5={access(5)}")
print(f"access.missing99={access(99)}")
print(f"access.expired1={expired}")
print(f"refresh.user1={RefreshToken.for_user(FakeUser(1))}")
print(f"access.wrongkey1={wrong_signature}")
