from ledger.net import http


def rates_for(day):
    """Exchange rates for `day` from the provider, as a list of (currency, rate)."""
    r = http.client.get("/rates", params={"date": day.isoformat()})
    return [tuple(x) for x in r.json_or([])]
