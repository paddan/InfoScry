# Collection ontology extensions

Status: implemented 2026-12-11. Builder's calls are recorded in the
[technical reference](../technical-reference.md#people-places-and-events).

Editors manage a collection's extraction vocabulary on the People & places tab.
GET and PUT /api/collections/{id}/entities/ontology use the shared collection
version and return {version, types}. A type has a name, description and list of
properties. Including a core type extends it. Each property has a name and a
kind (TEXT, NUMBER, DATE, CHOICE), a unit for numbers and options for choices.
An empty list uses the existing core schema. The server validates definitions
before saving. Duplicate names and ambiguous definitions are invalid.

Each run uses one snapshot of the definitions. Its effective schema identifies
the core version and canonical definitions. Editing settings alone never starts
a job. Previously read units with unchanged content stay current unless the
editor requests Extract again. Each mention can carry source-backed values.
Changing a definition preserves reviewed claims and their original meaning.

Comparable values can disagree across mentions. A difference is a lead for
review, not proof of contradiction. Present the competing values with their
supporting excerpts and compare only like property kinds, including matching
units for numbers.
