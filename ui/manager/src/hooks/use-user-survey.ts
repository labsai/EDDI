import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { useCan } from "@eddi/app-kit/hooks/use-auth";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { answerUserSurvey, getUserSurveyStatus, type UserSurveyStatus } from "@/lib/api/user-survey";

const USER_SURVEY_QUERY_KEY = ["eddi-user-survey"] as const;

/**
 * Whether to show the survey card, and how to answer it.
 *
 * The state lives on the backend so that one administrator's answer holds for
 * every other one. `enabled` (the link on the Updates page) and `show` (the card)
 * are false until the server says otherwise, and stay false when it cannot be asked (an older backend, a failure).
 */
export function useUserSurvey() {
  const queryClient = useQueryClient();
  const { data } = useQuery({
    queryKey: USER_SURVEY_QUERY_KEY,
    queryFn: getUserSurveyStatus,
    enabled: useCan("userSurvey.answer"),
    staleTime: Infinity,
    retry: false,
  });

  const mutation = useMutation({
    mutationFn: answerUserSurvey,
    // Gone on the click, whether or not the server could store it.
    onMutate: () => queryClient.setQueryData<UserSurveyStatus>(USER_SURVEY_QUERY_KEY, { enabled: true, show: false }),
    onError: (e) => toast.error(getErrorMessage(e)),
  });

  return { enabled: data?.enabled ?? false, show: data?.show ?? false, answer: mutation.mutate };
}
