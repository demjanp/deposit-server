# Query guide

`deposit.get.query` accepts Deposit Query Language (DQL) text, a parameter map, options and a Deposit token. Use uppercase DQL clauses. Neo4j evaluates native Cypher 25 expressions in `WHERE` and aggregate arguments. Graph access goes through DQL selectors and relationships in the active Namespace. Use Cypher Shell to call the procedure over Bolt.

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
SELECT Specimen.*
SELECT *
SELECT *.Code
SELECT *.*
SELECT OBJ($ids) AS item
SELECT OBJ($ids).Code
SELECT OBJ($ids).*
```

A Class name selects matching Objects. A `Class.Descriptor` selects that value. Use `AS` to give a result a short name.

`Specimen.*` expands every declared Descriptor, even when no Object has a value. `*` selects Objects across Classes, `*.Code` includes Classes declaring Code and `*.*` expands every declared Class/Descriptor pair. Each row binds one Class alternative. Columns use Class-qualified names such as `Specimen.Code` and `Context.Code`. Cells for other Classes have false presence and null targets.

Pass one UUID string or a list of UUID strings as `ids`. You can also write one or more comma-separated UUID string literals inside `OBJ(...)`. Only live Objects in the active Namespace can match. Their Classes determine the available fields. Use the same selector as an arrow endpoint.

Each wildcard expands in its place in the SELECT list, including `OBJ($ids).*`. Classes follow stored Class order, then Class UUID for ties. Within each Class, Descriptors follow stored ClassDescriptor order, then declaration UUID for ties. Streams, pages and query exports use this column order. `ORDER BY` affects rows only.

Use `SELECT DISTINCT` to return unique projected rows. For example, `SELECT DISTINCT Specimen.Mass AS mass` collapses duplicate Mass projections.

## Filter values

```text
SELECT Specimen.Code WHERE Specimen.Mass > 10
SELECT Specimen.Code WHERE Specimen.Code IN ['S-01', 'S-03']
SELECT Specimen.Code WHERE Specimen.Mass IS MISSING
SELECT Specimen.Code WHERE Specimen.Mass IS NULL AND Specimen.Mass IS NOT MISSING
SELECT Specimen.Code WHERE Specimen IN $ids AND Context IS NOT NULL
SELECT Specimen.Code WHERE Specimen = $id
SELECT Specimen.Code WHERE Specimen.Code <> Context.Code AND abs(Specimen.Mass * $scale) > 10
SELECT Specimen.Code AS "Sample code" WHERE toLower(`Sample code`) STARTS WITH 's' ORDER BY "Sample code"
```

Use `$name` parameters and provide their values in the second procedure argument. Parameters keep values separate from query text.

In predicates an Object or Object alias evaluates to its UUID, or null for an unmatched binding. Compare Objects by identity, test membership with `IN`, or test existence with `IS NOT NULL`. Selecting an Object still returns the Object. Only true predicates keep rows, so comparisons that evaluate to null drop out.

Use native arithmetic, comparisons, functions, type tests, `CASE` and collection expressions. For example, with the corresponding Descriptors declared on Find, these filters access a List, a DDict, a DateTime, a Point, a DGeometry and a DResource.

```text
SELECT Find.Name WHERE any(x IN Find.Measurements WHERE x > 10) AND Find.Attributes.material = 'bone'
SELECT Find.Name WHERE Find.Recorded.year = 2026 AND Find.Location.x > 0
SELECT Find.Name WHERE Find.Shape.srid = 4326 AND Find.Photo.resourceId = $resourceId
```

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

Explicit paths use caller-supplied positive hop bounds. For directed set matching, use a binding, UUID or list of UUIDs on each side.

```text
SELECT Specimen.Code WHERE RELATED(Specimen, $contextIds, 'foundIn')
SELECT OBJ($ids) AS s WHERE RELATED($ids, $contextIds, 'foundIn')
SELECT Specimen.Code WHERE RELATED(Specimen, $contextIds, 'foundIn', 3)
SELECT Specimen.Code WHERE RELATED(Specimen, $contextIds, '*', 2)
```

`RELATED` follows one outgoing edge by default. An optional positive integer literal gives the maximum path length, so `3` allows one through three edges. Every edge must carry the given label. Use `'*'` for any label, including paths that change labels. All Objects along the path must be live members in the active Namespace and every edge must belong to it. Reaching the starting Object requires an actual cycle or self-edge.

Both sets must be nonempty. Every left member must reach at least one right member and every right member must be reachable from the left. Members can share partners. Duplicate UUIDs have no effect. Unknown, deleted or out-of-scope members fail coverage.

Repeating the same unaliased Class asks which Objects participate at either end of a qualifying path within that Class. The same label and length rules apply.

```text
SELECT Feature.Name WHERE RELATED(Feature, Feature, 'disturbs')
SELECT Feature.Name WHERE NOT RELATED(Feature, Feature, 'disturbs')
```

For A → B → C with label `disturbs` and isolated D, the first query returns A, B and C once each. The second returns D. By contrast, `Feature-disturbs->Feature` requires a self-edge. Use separate aliases to select pairs.

## Aggregate and sort

```text
SELECT COUNT(Specimen) AS count
SELECT AVG(Specimen.Mass) AS mean, MAX(Specimen.Mass) AS largest
SELECT PERCENTILE(Specimen.Mass, 0.5) AS median
SELECT COUNT(DISTINCT Specimen.Mass) AS distinctMasses
SELECT Context.Code, SUM(toFloat(Specimen.Mass) * $scale) AS "Total mass" GROUP BY Context
SELECT Specimen.Code, Specimen.Mass GROUP BY Specimen.Mass
SELECT Context.Code AS context, COUNT(Specimen) AS specimens WHERE Specimen-foundIn->Context
SELECT Specimen.Code AS code ORDER BY code DESC
```

Give each aggregate an alias. `COUNT(Specimen)` counts non-null Object bindings, while `COUNT(Specimen.Mass)` counts non-null values. `SUM` requires numbers. Convert numeric text explicitly with `toFloat` or `toInteger`. Other aggregates include `AVG`, `MIN`, `MAX`, sample `STDEV` and continuous `PERCENTILE` with a fraction from 0 to 1. Use `DISTINCT` inside the call to discard duplicate inputs. Standalone `SELECT COLLECT(DISTINCT Specimen.Mass) AS mass` streams one row per distinct non-null value.

Without `GROUP BY`, an aggregate query groups on every ordinary selection. Use `GROUP BY` before `ORDER BY` to choose keys independently of the result columns, even without aggregates. For example, `SELECT Context.Code, COUNT(Specimen) AS specimens GROUP BY Context` keeps different Context Objects separate even when their codes match. Object keys use UUIDs. Descriptor keys include the value, type and presence, so a missing value and an explicit null form separate groups.

When other selected values vary within a group, they all come from the same first matching binding in the server's internal UUID order. [Page targets](#query-page-identities) identify the Objects in that representative binding. Without `ORDER BY`, result order is unspecified.

## Names and binding

Double-quote Class names, Descriptor names and aliases containing spaces or special characters. Double an embedded quote, as in `SELECT "Sample set"."Dry mass" AS "Mass in ""g"""`. Use the exact alias in `ORDER BY` and backticks around non-simple identifiers in native expressions.

To select two Objects of the same Class, use aliases:

```text
SELECT Specimen AS a, Specimen AS b WHERE a-relatedTo->b
```

Automatic matching starts from the first ordinary selection, or the first aggregate input binding if there are no ordinary selections. It follows the shortest declared Class paths, including equally short alternatives, and uses scoped graph reachability when no Class route applies. Branches sharing an intermediate Object stay together even if it is hidden. Repeated paths to the same binding count once. Missing branches yield null with false presence while the root and matching siblings remain available to `WHERE`.

```text
SELECT Area.Name, Feature.Name, Find.Name WHERE Area-contains->Feature
SELECT Area.Name, Find.Name WHERE Area-contains->Find OR Area.Name = 'A2'
SELECT Area.Name, Find.Name WHERE NOT Area-contains->Find OR Area.Name = 'A2'
```

Positive arrows and `RELATED` between bindings constrain the actual pair. Automatic matching connects the remaining bindings. In the first query, when the route to Find passes through Feature, it uses the Feature that Area contains. A missing Find leaves a null cell.

Each Boolean alternative can qualify independently. In the second query A2 also returns its automatically connected Finds, or a null Find if none match. Unrelated Finds stay out. The third query tests the negated arrow on automatically matched bindings. An absent endpoint makes the arrow false. Only true alternatives qualify, and overlapping alternatives count each complete tuple of Object identities and null slots once before grouping or paging.

Automatic matching has no default hop limit. Pass a positive integer `maxHops` to bound it. Explicit arrows keep their own bounds. Subgraph export still defaults to 16 hops.

## Large results

`deposit.get.query` streams results. Set `timeoutMs` to a positive number of milliseconds for a request deadline. The default `0` leaves the deadline unset. Use `deposit.get.queryPage` for cursor paging. Pass the same query, parameters, and options when requesting the next page and supply the cursor from the previous response. The default page size is 200 and the maximum is 1,000. Cursors bind to the actor, Namespace, query, and revision. After a revision conflict, refresh and start a new page request.

## Query page identities

Every page includes the Namespace revision checked during that read, including empty and last pages. Each row has a `targets` map keyed by the same output names as `values` and `presence`. For example, `SELECT Specimen.Code AS code` returns the bound Object UUID in `targets.code.objectId` and `Code` in `targets.code.descriptor`. A projected Object has a null descriptor. Missing and explicitly null values on a bound Object retain their targets. An unmatched Object has a null target.

In a grouped row, ordinary cells retain the targets of the displayed representative. For example, in `SELECT Context.Code, COUNT(Specimen) AS specimens GROUP BY Context.Code`, editing through the Code target changes only that one Context, even when several share the code. Aggregates and COLLECT have null targets. DISTINCT retains a target only if that binding's Object is explicitly projected, including in grouped results. Use the page revision to detect stale edits and respect normal write permissions. A target conveys no write authority. The native streaming procedure keeps its existing columns.

See the [procedure reference](procedures.md) for exact procedure signatures and call templates.
