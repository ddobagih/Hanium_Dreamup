"""Accept v1.3 consent for post-walk uploads using the active internet connection."""
from alembic import context, op
from alembic.script import ScriptDirectory
import sqlalchemy as sa

revision = "202611210001"
down_revision = "202610110001"
branch_labels = None
depends_on = None


def _update(upgrading: bool) -> None:
    # Reuse the exact v1.2 trigger-update logic. Preserve immutable receipt history on downgrade.
    scripts = ScriptDirectory.from_config(op.get_context().config)
    previous = scripts.get_revision("202609300006").module
    v12 = previous._v10_v11_expression() + (
        f" OR (policy_version = 'FP-013-1.2.0' AND item_versions = '{previous._V12_ITEMS}'::jsonb)"
    )
    v13_items = previous._V12_ITEMS.replace("1.2.0", "1.3.0")
    v13 = v12 + f" OR (policy_version = 'FP-013-1.3.0' AND item_versions = '{v13_items}'::jsonb)"
    op.execute("LOCK TABLE public.privacy_consent_events IN ACCESS EXCLUSIVE MODE")
    has_current_receipts = not upgrading and op.get_bind().execute(sa.text(
        "SELECT EXISTS (SELECT 1 FROM public.privacy_consent_events WHERE policy_version = 'FP-013-1.3.0')"
    )).scalar_one()
    if has_current_receipts and any(
        step.revision == previous.revision
        for step in scripts.iterate_revisions(revision, context.get_revision_argument())
    ):
        raise RuntimeError("Cannot downgrade past consent v1.2 with v1.3 receipts")
    if upgrading:
        previous._replace_version_constraint(v13)
    for signature, fragments in (
        (previous._VALIDATOR_SIGNATURE, previous._VALIDATOR_FRAGMENTS),
        (previous._REPORT_INGEST_TRIGGER_SIGNATURE, previous._REPORT_INGEST_FRAGMENTS),
    ):
        edits = tuple((current, current.replace("1.2.0", "1.3.0"), count) for _, current, count in fragments)
        previous._rewrite_function(signature, edits if upgrading else previous._reversed(edits))
    if not upgrading and not has_current_receipts:
        previous._replace_version_constraint(v12)


def upgrade() -> None:
    _update(True)


def downgrade() -> None:
    _update(False)
