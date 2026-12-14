# Query guide

`deposit.get.query` accepts Deposit Query Language text, a parameter map, options and a Deposit token. It is not Cypher. Use Cypher Shell to call the procedure over Bolt.

```cypher
CALL deposit.get.query(
  'SELECT Specimen.Code AS code WHERE Specimen.Mass >= $minimum ORDER BY code',
  {minimum: 10.0},
  {},
  $token
) YIELD data, columns, presence
RETURN data, columns, presence;
```

The sample graph in the [quickstart](quickstart.md) provides `Specimen.Code`, `Specimen.Mass` and `Context.Code`.

## Select fields

```text
SELECT Specimen.Code
SELECT Specimen.Code AS code, Specimen.Mass AS mass
SELECT Specimen AS specimen
```

A Class name selects matching Objects. A `Class.Descriptor` selects that value. Use `AS` to give a result a short name.

Use `SELECT DISTINCT` to return unique projected rows. For example, `SELECT DISTINCT Specimen.Mass AS mass` collapses duplicate Mass projections.

## Filter values

```text
SELECT Specimen.Code WHERE Specimen.Mass > 10
SELECT Specimen.Code WHERE Specimen.Code IN ['S-01', 'S-03']
SELECT Specimen.Code WHERE Specimen.Mass IS MISSING
SELECT Specimen.Code WHERE Specimen.Mass IS NULL AND Specimen.Mass IS NOT MISSING
```

Use `$name` parameters and provide their values in the second procedure argument. Parameters keep values separate from query text.

Comparisons support `=`, `<>`, `!=`, `<`, `<=`, `>`, `>=`, and `IN`. Combine predicates with `AND`, `OR`, and `NOT`, and use parentheses to group them.

`IS NULL` matches both a missing Descriptor and an explicit null value. Add `IS NOT MISSING` to select only explicit nulls. Query results include `presence` metadata so clients can distinguish a present null from a missing value.

## Match relationships

```text
SELECT Specimen.Code WHERE Specimen-foundIn->Context
SELECT Specimen.Code WHERE NOT Specimen-foundIn->Context
SELECT Specimen.Code, Context.Code WHERE Specimen-foundIn->Context
```

An arrow matches outgoing relationships. `<-label-` matches incoming, and `-label-` matches either direction. Without a label, a relationship of any label matches. A relationship-only endpoint is an existential condition; `NOT Specimen-foundIn->Context` means no related Context exists.

For bounded paths, give both limits:

```text
SELECT Specimen.Code WHERE Specimen-*1..3->Context
```

Explicit paths use caller-supplied positive hop bounds. Automatic connectivity and subgraph export share a default of 16 hops. For automatic connectivity, pass a positive integer to change it.

## Aggregate and sort

```text
SELECT COUNT(Specimen) AS count
SELECT AVG(Specimen.Mass) AS mean, MAX(Specimen.Mass) AS largest
SELECT PERCENTILE(Specimen.Mass, 0.5) AS median
SELECT COUNT(DISTINCT Specimen.Mass) AS distinctMasses
SELECT Context.Code AS context, COUNT(Specimen) AS specimens WHERE Specimen-foundIn->Context
SELECT Specimen.Code AS code ORDER BY code DESC
```

Supported aggregates are `COUNT`, `SUM`, `AVG`, `MIN`, `MAX`, `STDEV` and `PERCENTILE`. Aggregate results need aliases. `PERCENTILE` requires a numeric fraction from `0` to `1` as its second argument. `COLLECT` is a separate value stream, for example `SELECT COLLECT(Specimen.Mass) AS mass`.

Without `GROUP BY`, an aggregate query groups on every ordinary selection. Use `GROUP BY` before `ORDER BY` to choose keys independently of the result columns, even without aggregates. For example, `SELECT Context.Code, COUNT(Specimen) AS specimens GROUP BY Context` keeps different Context Objects separate even when their codes match. Object keys use UUIDs. Descriptor keys include the value, type and presence, so a missing value and an explicit null form separate groups.

When other selected values vary within a group, they all come from the same first matching binding in the server's internal UUID order. Grouped rows have no edit targets. Without `ORDER BY`, result order is unspecified.

## Names and binding

Quote Class or Descriptor names containing spaces or special characters with double quotes. For example: `SELECT "Sample set"."Dry mass" AS mass`.

To select two Objects of the same Class, use aliases:

```text
SELECT Specimen AS a, Specimen AS b WHERE a-relatedTo->b
```

Selected Objects must be connected by explicit relationship predicates or the query's automatic same-Namespace connectivity rule. Disconnected bindings are rejected to prevent accidental Cartesian results.

For implicit queries whose selected Classes are connected by declared Class relationships, the first binding acts as the root. Other selections follow the shortest declared Class paths from that root, within the automatic hop bound. A selection without a matching Object along those paths returns null with its presence flag unset. Explicit relationship predicates match the Object paths specified in the query.

## Large results

`deposit.get.query` streams results. Set `timeoutMs` to a positive number of milliseconds for a request deadline. The default `0` leaves the deadline unset. Use `deposit.get.queryPage` for cursor paging. Pass the same query, parameters, and options when requesting the next page and supply the cursor from the previous response. The default page size is 200 and the maximum is 1,000. Cursors bind to the actor, Namespace, query, and revision. After a revision conflict, refresh and start a new page request.

## Query page identities

Every page includes the Namespace revision checked during that read, including empty and last pages. Each row has a `targets` map keyed by the same output names as `values` and `presence`. For example, `SELECT Specimen.Code AS code` returns the bound Object UUID in `targets.code.objectId` and `Code` in `targets.code.descriptor`. A projected Object has a null descriptor. Missing and explicitly null values on a bound Object retain their targets. An unmatched Object has a null target.

Aggregates, groups and COLLECT return null targets. DISTINCT retains a target only if that binding's Object is explicitly projected. Identity never changes which rows are returned. Use the page revision to detect stale edits and respect normal write permissions. A target conveys no write authority. The native streaming procedure keeps its existing columns.

See the [procedure reference](procedures.md) for exact procedure signatures and call templates.
