# Collection ontology implementation

1. Add versioned editor settings and validate collection definitions at the API boundary.
2. Snapshot the definitions when queuing a job. Build the prompt and validate
   each mention against its type and source. Retain the snapshot with the
   cached answer for recovery.
3. Persist typed values with each mention. Expose them on the source-linked
   profile and highlight differences among comparable visible values.
4. Exercise collection isolation, concurrent edits, retries, restored text,
   legacy data, and frontend behavior. Run the normal project checks.
