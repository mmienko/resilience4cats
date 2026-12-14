"""KeyedAdmissionController charts: whole keys turned away, so keys don't bounce between the backend and the fallback."""

from .common import CAPACITY_COLOR, new_figure, read_samples, save


def render(entry, data_dir, out_path):
    samples = read_samples(data_dir / entry["samples_file"])
    elapsed = samples["elapsed_s"]

    fig, ax_rate = new_figure()

    # Left axis: rates, as in the admission-controller charts. Client input rate is the load before the controller;
    # client allowed rate is what it lets through to the backend; backend actual rate is the goodput.
    capacity_line, = ax_rate.plot(
        elapsed, samples["capacity_rps"], color=CAPACITY_COLOR, linewidth=1.5, linestyle="--", label="backend capacity"
    )
    offered_line, = ax_rate.plot(
        elapsed, samples["offered_rps"], color="#95a5a6", linewidth=1.0, alpha=0.6, label="client input rate"
    )
    admitted_line, = ax_rate.plot(
        elapsed, samples["admitted_rps"], color="#2c3e50", linewidth=2.0, label="client allowed rate"
    )
    accepted_line, = ax_rate.plot(
        elapsed, samples["accepted_rps"], color="#16a085", linewidth=1.0, alpha=0.7, label="backend actual rate"
    )

    # Right axis, in [0, 1]: what the controller turns away (the keyed share, or the probabilistic rejection
    # probability), the failure ratio of admitted calls, and the keys that bounced between the backend and the fallback
    # (switched more than once) in the last second: the property a keyed controller is for.
    ax_frac = ax_rate.twinx()
    failure_line, = ax_frac.plot(
        elapsed, samples["failure_ratio"], color="#8e44ad", linewidth=1.0, alpha=0.6, linestyle=":",
        label="failure ratio"
    )
    turned_away_line, = ax_frac.plot(
        elapsed, samples["turned_away"], color="#c0392b", linewidth=1.5, alpha=0.85, label="turned away"
    )
    bounced_line, = ax_frac.step(
        elapsed, samples["bounced_keys"], where="post", color="#e67e22", linewidth=1.5, label="keys bounced (last 1 s)"
    )
    ax_frac.fill_between(elapsed, samples["bounced_keys"], step="post", color="#e67e22", alpha=0.15)
    ax_frac.set_ylabel("fraction of calls / keys")
    ax_frac.set_ylim(-0.02, 1.02)

    handles = [
        admitted_line, accepted_line, offered_line, capacity_line, failure_line, turned_away_line, bounced_line
    ]
    save(fig, ax_rate, entry, handles, out_path, ncol=4)
