import { useState, useCallback, useEffect } from 'react';
import { clientId } from "@eddi/app-kit/lib/client-id";
import { onOlderWorkAdded, readTemplates, writeTemplates, type DiscussionTemplate } from "@/lib/saved-work";

export type { DiscussionTemplate };

function store(templates: DiscussionTemplate[]) {
  try {
    writeTemplates(templates);
  } catch {
    // localStorage may be full or unavailable (private browsing)
  }
}

/** Kept per person and across sign-out: a saved template is the person's own work. */
export function useTemplates() {
  const [templates, setTemplates] = useState<DiscussionTemplate[]>(readTemplates);

  useEffect(() => onOlderWorkAdded(() => setTemplates(readTemplates())), []);

  const saveTemplate = useCallback((template: Omit<DiscussionTemplate, 'id' | 'createdAt'>) => {
    const newTemplate: DiscussionTemplate = {
      ...template,
      id: clientId("template"),
      createdAt: new Date().toISOString(),
    };
    setTemplates(prev => {
      const next = [newTemplate, ...prev];
      store(next);
      return next;
    });
    return newTemplate;
  }, []);

  const deleteTemplate = useCallback((id: string) => {
    setTemplates(prev => {
      const next = prev.filter(t => t.id !== id);
      store(next);
      return next;
    });
  }, []);

  const getTemplate = useCallback((id: string) => {
    return templates.find(t => t.id === id);
  }, [templates]);

  return { templates, saveTemplate, deleteTemplate, getTemplate };
}
