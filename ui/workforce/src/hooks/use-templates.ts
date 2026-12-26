import { useState, useCallback, useEffect } from 'react';
import { clientId } from "@eddi/app-kit/lib/client-id";
import { changeTemplates, onSavedWorkChanged, readTemplates, type DiscussionTemplate } from "@/lib/saved-work";

export type { DiscussionTemplate };

/** Kept per person and across sign-out: a saved template is the person's own work. */
export function useTemplates() {
  const [templates, setTemplates] = useState<DiscussionTemplate[]>(readTemplates);

  useEffect(() => onSavedWorkChanged(() => setTemplates(readTemplates())), []);

  const saveTemplate = useCallback((template: Omit<DiscussionTemplate, 'id' | 'createdAt'>) => {
    const newTemplate: DiscussionTemplate = {
      ...template,
      id: clientId("template"),
      createdAt: new Date().toISOString(),
    };
    setTemplates(changeTemplates(templates, list => [newTemplate, ...list]));
    return newTemplate;
  }, [templates]);

  const deleteTemplate = useCallback((id: string) => {
    setTemplates(changeTemplates(templates, list => list.filter(t => t.id !== id)));
  }, [templates]);

  const getTemplate = useCallback((id: string) => {
    return templates.find(t => t.id === id);
  }, [templates]);

  return { templates, saveTemplate, deleteTemplate, getTemplate };
}
