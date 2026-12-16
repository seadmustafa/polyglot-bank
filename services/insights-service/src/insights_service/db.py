"""Connection pool and schema migrations for the read model."""

from pathlib import Path

from psycopg import AsyncConnection
from psycopg.rows import TupleRow
from psycopg_pool import AsyncConnectionPool

# Any fixed number works; it only has to be the same in every replica.
_MIGRATION_LOCK = 4_041_985


async def open_pool(dsn: str, max_size: int) -> AsyncConnectionPool[AsyncConnection[TupleRow]]:
    """Open a pool and wait until one connection works."""
    pool: AsyncConnectionPool[AsyncConnection[TupleRow]] = AsyncConnectionPool(
        dsn, min_size=1, max_size=max_size, open=False, kwargs={"application_name": "insights"}
    )
    await pool.open(wait=True, timeout=30)
    return pool


def migration_scripts() -> list[tuple[int, str]]:
    """The packaged SQL migrations as (version, script), oldest first."""
    folder = Path(__file__).parent / "migrations"
    return sorted(
        (int(entry.name.split("_", 1)[0]), entry.read_text(encoding="utf-8"))
        for entry in folder.glob("*.sql")
    )


async def migrate(pool: AsyncConnectionPool[AsyncConnection[TupleRow]]) -> list[int]:
    """Apply pending migrations under an advisory lock; return the versions applied."""
    applied: list[int] = []
    async with pool.connection() as conn, conn.transaction():
        await conn.execute("SELECT pg_advisory_xact_lock(%s)", (_MIGRATION_LOCK,))
        await conn.execute(
            """
            CREATE TABLE IF NOT EXISTS schema_migrations (
                version    INTEGER     PRIMARY KEY,
                applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """
        )
        cursor = await conn.execute("SELECT version FROM schema_migrations")
        done = {row[0] for row in await cursor.fetchall()}
        for version, script in migration_scripts():
            if version in done:
                continue
            # Scripts are files shipped inside the package, never user input.
            await conn.execute(script.encode())
            await conn.execute("INSERT INTO schema_migrations (version) VALUES (%s)", (version,))
            applied.append(version)
    return applied
