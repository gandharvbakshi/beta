"""Emit only synthetic private preview, inert plan and Standard control wires for JVM replay."""
import asyncio
from base64 import b64encode
from contextlib import redirect_stdout
from copy import deepcopy
from io import StringIO
import json
import logging
import os
from pathlib import Path
import re
import sys
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

sys.dont_write_bytecode = True
IDENT = "a" * 64
ADDRESS = "synthetic-saved-address"
REQUEST = "76c15875-beca-4a16-82d9-2da4fe0e46f6"
PROVIDERS = ("gemini", "openai", "deepseek")
PREVIEW = "shopper-pick-v3"
PLAN = "shopper-plan-v4"
GOODS = (
    ("Rice", "1 kg", 85), ("Dal", "500 g", 77), ("Milk", "1 L", 64),
    ("Atta", "1 kg", 51), ("Sugar", "1 kg", 48), ("Tea", "250 g", 135),
    ("Curd", "400 g", 42), ("Onions", "1 kg", 39), ("Potatoes", "1 kg", 44),
    ("Bread", "400 g", 45), ("Eggs", "6 pcs", 74), ("Butter", "100 g", 60),
    ("Salt", "1 kg", 28), ("Turmeric", "100 g", 42), ("Bananas", "6 pcs", 58),
    ("Biscuits", "200 g", 35),
)
ALIASES = {"cheeni": "sugar", "chai": "tea", "anda": "eggs", "makkhan": "butter", "doodh": "milk",
           "biscuit": "biscuits"}
BASKETS = (
    ("dal aur cheeni, chai", (("dal", "dal", 1), ("cheeni", "sugar", 1), ("chai", "tea", 1))),
    ("bread aur anda, makkhan", (("bread", "bread", 1), ("anda", "eggs", 1), ("makkhan", "butter", 1))),
    ("rice and salt, tea", (("rice", "rice", 1), ("salt", "salt", 1), ("tea", "tea", 1))),
    ("2 litre doodh, chai aur cheeni, biscuit", (("2 litre doodh", "milk", 2), ("chai", "tea", 1),
                                                   ("cheeni", "sugar", 1), ("biscuit", "biscuits", 1))),
    ("rice, tea, eggs", (("rice", "rice", 1), ("tea", "tea", 0), ("eggs", "eggs", 1))),
    ("tea", (("tea", "tea", 0),)),
    (", ".join(name.lower() for name, _, _ in GOODS[:-1]),
     tuple((name.lower(), name.lower(), 1) for name, _, _ in GOODS[:-1])),
)


def wire(*fields):
    return "\t".join(b64encode((f if isinstance(f, str) else json.dumps(f)).encode()).decode("ascii") for f in fields)


def product(ordinal, name, pack, price):
    return dict(productId=f"product-{ordinal}", parentProductId=f"group-{ordinal}", displayName=name,
                inStock=True, isAvail=True, isPromoted=False, variations=[dict(
                    spinId=f"spin-{ordinal}", skuId=f"sku-{ordinal}", displayName=name, quantityDescription=pack,
                    maxQuantity=12, isInStockAndAvailable=True, price=dict(offerPrice=price, mrp=price))])


def tokens(text):
    # Match the generic plural tolerance of the older synthetic search stand-in.
    def base(word):
        if word.endswith(("xes", "ches", "shes", "oes")):
            return word[:-2]
        if word.endswith("ies") and len(word) > 4:
            return word[:-3] + "y"
        return word[:-1] if len(word) > 3 and word.endswith("s") and not word.endswith(("ss", "us")) else word
    return {base(word) for word in re.findall(r"[^\W\d_]+|\d+", text.casefold())}


async def produce():
    from swiggy_cart_receipt_wire import join
    from swiggy_mcp import CartSnapshot, PlanSigner, SwiggyError, SwiggyService
    from swiggy_shopper_model import ShopperModel
    from swiggy_simple_shopper import issue_simple_preview
    from swiggy_standard_cart import SimpleShopperGrant, issue_shopper_preview, issue_standard_plan

    cards = {name.casefold(): product(i, name, pack, price) for i, (name, pack, price) in enumerate(GOODS, 1)}
    facts = {name.casefold(): (name, pack, price * 100) for name, pack, price in GOODS}

    def service_for(expected):
        absent = {key for _, key, units in expected if not units}

        async def read(owner, tool, args, **kwargs):
            assert owner == IDENT
            if tool == "get_orders":
                return {"data": {"orders": []}}
            if tool == "your_go_to_items":
                return {"data": {"items": []}}
            assert tool == "search_products" and args["addressId"] == ADDRESS and args["offset"] == 0
            query = args["query"]
            terms = {term for token in tokens(query) for term in tokens(ALIASES.get(token, token))}
            return {"data": {"query": query, "products": deepcopy([card for key, card in cards.items()
                                                                    if key not in absent and terms & tokens(key)])}}

        service = SwiggyService.__new__(SwiggyService)
        service.call = read
        service.checkout = SimpleNamespace(assert_cart_editable=AsyncMock())
        service.config = SimpleNamespace(cart_mutation_enabled=True, checkout_enabled=False, plan_ttl_seconds=300)
        service.signer = PlanSigner(b"synthetic-wire-only-not-a-secret")
        service._expected_cart_address_id = AsyncMock(return_value=ADDRESS)
        service._cart_snapshot = AsyncMock(return_value=CartSnapshot([], True, ADDRESS))
        service.apply_cart = AsyncMock(side_effect=AssertionError("no apply"))
        return service

    lines = []
    for words, expected in BASKETS:
        read_rows = [dict(source=source, product=source.removeprefix("2 litre "), query=key,
                          size="2 litre" if units == 2 else "", count="", pack="", constraint="")
                     for source, key, units in expected]

        async def response(_prompt, _schema, packet):
            if type(packet) is str:
                assert packet == words
                return dict(scope="independent", rows=read_rows)
            return dict(rows=[dict(row=r["row"], picks=[dict(index=1, check=False)]) for r in packet["rows"]])

        for provider in PROVIDERS:
            service = service_for(expected)
            preview_calls, plan_calls = AsyncMock(side_effect=response), AsyncMock(side_effect=response)
            preview_model = SimpleNamespace(provider_name=provider, _preview_call=preview_calls)
            plan_model = SimpleNamespace(provider_name=provider, _preview_call=plan_calls)
            args = service, IDENT, ADDRESS, REQUEST, words
            preview = await issue_simple_preview(*args, provider=preview_model, consent_version=PREVIEW)
            service._cart_snapshot.assert_not_awaited()
            try:
                await issue_standard_plan(*args, simple_grant=SimpleShopperGrant(preview_model, provider, PREVIEW, "plan"))
            except SwiggyError as error:
                assert error.reason == "cart_plan_input_invalid"
            else:
                raise AssertionError("preview grant accepted for plan")
            signed = await issue_standard_plan(*args, detached=True,
                                               simple_grant=SimpleShopperGrant(plan_model, provider, PLAN, "plan"))
            preview_calls.assert_awaited()
            plan_calls.assert_awaited()
            assert preview_calls.await_args_list == plan_calls.await_args_list
            assert preview["rows"] == signed["rows"] and len(preview["rows"]) == len(expected)
            assert bool(signed["plan"]) == any(n for _, _, n in expected)
            if signed["plan"] is not None:
                p = signed["plan"]
                claim = service.signer.verify(join(p["confirmationToken"], p.get("confirmationPayload")), installation_id=IDENT)
                assert claim["version"] == 4 and claim["provider"] == provider and p["cartMutationEnabled"] is False
            for row, (source, key, units) in zip(preview["rows"], expected, strict=True):
                assert row["source"] == source
                if units:
                    offer = row["offer"]
                    assert (row["status"], offer["skuId"], offer["cartUnits"]) == (
                        "selected", cards[key]["variations"][0]["skuId"], units)
                    assert (offer["name"], offer["pack"], offer["unitPricePaise"]) == facts[key]
                else:
                    assert row["status"] == "not_matched" and row["offer"] is None
            preview_calls.reset_mock()
            plan_calls.reset_mock()
            standard = await issue_standard_plan(*args)
            exact = await issue_standard_plan(*args, allow_exact_totals=True)
            preview_calls.assert_not_awaited()
            plan_calls.assert_not_awaited()
            assert [(r["source"], r["status"], r["offer"]) for r in exact["rows"]] == [
                (r["source"], r["status"], r["offer"]) for r in preview["rows"]]
            service.apply_cart.assert_not_awaited()
            for row, baseline in zip(preview["rows"], standard["rows"], strict=True):
                assert row["source"] == baseline["source"]
                if row["offer"] and row["offer"]["cartUnits"] > 1 and baseline["status"] == "not_matched":
                    assert baseline["offer"] is None
                else:
                    assert (row["status"], row["offer"]) == (baseline["status"], baseline["offer"])
            lines.append(wire(words, ADDRESS, REQUEST, provider, preview, signed, standard))

    # Genuine retired server output used only as the negative Android decoder control.
    async def legacy_response(_prompt, _schema, packet, **_kwargs):
        if type(packet) is str:
            return dict(scope="independent", rows=[dict(source="rice", query="rice")])
        return dict(rows=[dict(row=r["row"], eligible=[1] if r["options"] else []) for r in packet["rows"]])

    legacy_service = service_for((("rice", "rice", 1),))
    legacy = await issue_shopper_preview(legacy_service, IDENT, ADDRESS, REQUEST, "rice",
                                         shopper_model=ShopperModel(SimpleNamespace(_preview_call=legacy_response)),
                                         provider="deepseek")
    assert legacy["consentVersion"] == "shopper-v1" and legacy["rows"][0]["status"] == "selected"
    legacy_service._cart_snapshot.assert_not_awaited()
    legacy_service.apply_cart.assert_not_awaited()
    return "\n".join([f"BETA_SHOPPER_V3_V4\t{len(lines)}", *lines,
                      wire("rice", ADDRESS, REQUEST, "deepseek", legacy), ""])


if __name__ == "__main__":
    if not __debug__ or sys.argv[1:] != ["--synthetic-only"]:
        raise SystemExit("requires checked synthetic replay mode")
    logging.disable(logging.CRITICAL)
    backend = Path(__file__).resolve().parents[2] / "beta backend"
    sys.path.insert(0, str(backend))
    try:
        with patch.dict(os.environ, dict(BETA_INTENT_ENABLED="true", BETA_INTENT_AUDIENCE="allowlist",
                        BETA_INTENT_ALLOWED_INSTALLATIONS=IDENT, SWIGGY_STANDARD_CART_PLAN="1",
                        SWIGGY_SHOPPER_CART_PLAN="1", SWIGGY_SIMPLE_SHOPPER="1", SWIGGY_SHOPPER_TEXT_ONLY="0",
                        SWIGGY_SEARCH_PRICE_CONTRACT="swiggy-search-inr-v1"), clear=True), redirect_stdout(StringIO()):
            result = asyncio.run(produce())
    except Exception:
        raise SystemExit("offline shopper wire verification failed") from None
    sys.stdout.buffer.write(result.encode("ascii"))
